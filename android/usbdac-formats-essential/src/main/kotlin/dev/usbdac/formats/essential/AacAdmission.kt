package dev.usbdac.formats.essential

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Private evidence only. Nothing in the source router or decoder selects this format yet. */
internal class AacLedger(val channels: Int, val sampleRate: Int, codecConfig: ByteArray,
    val codedFrames: Long, val audibleStart: Long, val audibleFrames: Long,
    packets: List<AacPacket>) {
    private val config = codecConfig.copyOf()
    val codecConfig: ByteArray get() = config.copyOf()
    val packets: List<AacPacket> = java.util.Collections.unmodifiableList(packets.toList())
    init {
        require(channels in 1..2 && sampleRate == 48000 && config.size in 2..64)
        require(codedFrames > 0 && audibleStart >= 0 && audibleFrames > 0 && audibleStart <= codedFrames && audibleFrames <= codedFrames - audibleStart)
        require(packets.isNotEmpty() && packets.size <= 131072)
    }
    /** UFA1 is private and intentionally rejected by the existing UFD4/UFD5 decoder. */
    fun descriptor(): ByteArray = ByteBuffer.allocate(48 + config.size).order(ByteOrder.LITTLE_ENDIAN)
        .put("UFA1".toByteArray(Charsets.US_ASCII)).putInt(channels).putInt(sampleRate)
        .putLong(codedFrames).putLong(audibleStart).putLong(audibleFrames)
        .putInt(packets.size).putInt(config.size).putInt(1024).put(config).array()
}

internal data class AacPacket(val position: Long, val size: Int, val codedStart: Long, val codedFrames: Int, val headerBytes: Int = 0)

internal sealed interface AacAdmissionResult {
    data class Qualified(val ledger: AacLedger) : AacAdmissionResult
    data class Unqualified(val reason: String) : AacAdmissionResult
    data class Corrupt(val reason: String) : AacAdmissionResult
    data class Protected(val reason: String) : AacAdmissionResult
}

/** Header-only ADTS traversal. The cursor and identity checks belong to the existing local owner. */
internal object AacAdtsAdmission {
    fun inspect(cursor: ContainerHeaderCursor): AacAdmissionResult {
        try {
            val packets = ArrayList<AacPacket>()
            var at = 0L; var coded = 0L; var channels = 0
            while (at < cursor.length) {
                cursor.node(0)
                if (cursor.length - at < 7) return AacAdmissionResult.Corrupt("truncated ADTS header")
                val h = cursor.read(at, 7); fun b(i: Int) = h[i].toInt() and 255
                if (b(0) != 255 || b(1) and 0xf6 != 0xf0) return AacAdmissionResult.Corrupt("invalid ADTS sync or layer")
                val profile = (b(2) ushr 6) + 1
                val frequency = (b(2) ushr 2) and 15
                val channelConfig = ((b(2) and 1) shl 2) or (b(3) ushr 6)
                val frameSize = ((b(3) and 3) shl 11) or (b(4) shl 3) or (b(5) ushr 5)
                val blocks = (b(6) and 3) + 1
                val noCrc = b(1) and 1 != 0
                if (profile != 2 || frequency != 3 || channelConfig !in 1..2 || blocks != 1)
                    return AacAdmissionResult.Unqualified("ADTS profile, geometry or raw blocks")
                if (!noCrc) return AacAdmissionResult.Unqualified("ADTS CRC requires independent qualification")
                if (frameSize <= 7 || frameSize.toLong() > cursor.length - at)
                    return AacAdmissionResult.Corrupt("ADTS frame bounds")
                if (channels != 0 && channels != channelConfig) return AacAdmissionResult.Unqualified("ADTS configuration changed")
                if (packets.size >= 131072) return AacAdmissionResult.Unqualified("ADTS access unit limit")
                channels = channelConfig
                packets += AacPacket(at, frameSize, coded, 1024, 7)
                coded = Math.addExact(coded, 1024L); at = Math.addExact(at, frameSize.toLong())
            }
            if (packets.isEmpty()) return AacAdmissionResult.Corrupt("empty ADTS")
            val asc = byteArrayOf(((2 shl 3) or (3 ushr 1)).toByte(), (((3 and 1) shl 7) or (channels shl 3)).toByte())
            return AacAdmissionResult.Qualified(AacLedger(channels, 48000, asc, coded, 0, coded, packets.toList()))
        } catch (limit: ContainerHeaderCursor.Limit) {
            return AacAdmissionResult.Unqualified(limit.message ?: "ADTS budget")
        } catch (error: ArithmeticException) {
            return AacAdmissionResult.Corrupt("ADTS arithmetic")
        }
    }
}
