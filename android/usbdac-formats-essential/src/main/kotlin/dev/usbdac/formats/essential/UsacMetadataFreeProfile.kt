package dev.usbdac.formats.essential

/** Strict mono/stereo metadata-free or single-uniDRC subset of pinned libxaac syntax. */
internal object UsacMetadataFreeProfile {
    private class Bits(private val bytes: ByteArray) {
        var bit = 0
        var limit = bytes.size * 8
        fun read(count: Int): Int {
            if (count !in 1..24 || bit.toLong() + count > limit) throw IllegalArgumentException("truncated USAC syntax")
            var value = 0
            repeat(count) { value = (value shl 1) or ((bytes[bit ushr 3].toInt() ushr (7 - (bit and 7))) and 1); bit++ }
            return value
        }
        fun bytes(count: Int): ByteArray = ByteArray(count) { read(8).toByte() }
        fun skip(count: Long) { if (count < 0 || count > limit.toLong() - bit) throw IllegalArgumentException("USAC extent"); bit += count.toInt() }
        fun paddingIsZero(): Boolean { while (bit < limit) if (read(1) != 0) return false; return true }
    }
    internal data class Profile(val rate: Int, val frameIndex: Int, val channels: Int, val noiseFilling: Int, val audioPreroll: Boolean,
                                val drcConfig: String?, val loudness: String?, val streamId: String?, val sbrConfig: String?) {
        val sampleRateHz: Int get() = if (rate > 0) rate else UsacMetadataFreeProfile.rates[-rate - 1]
        val requiresDrc: Boolean get() = drcConfig != null
        val outputFrames: Int get() = when (frameIndex) { 0 -> 768; 1 -> 1024; 2, 3 -> 2048; 4 -> 4096; else -> 0 }
        val requestedIdentity: String get() = if (requiresDrc) "usac-s24:drc-required:e=0:t=-24:n=0" else "usac-s24-no-downmix-no-conceal-no-limiter:drc-disabled"
        fun processing(): UsacNativeSession.Processing {
            fun decode(value: String?): ByteArray? = value?.let { text ->
                ByteArray(text.length / 2) { index -> text.substring(index * 2, index * 2 + 2).toInt(16).toByte() }
            }
            return UsacNativeSession.Processing(requiresDrc, config = decode(drcConfig), loudness = decode(loudness))
        }
    }
    private val rates = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350,
        0, 0, 57600, 51200, 40000, 38400, 34150, 28800, 25600, 20000, 19200, 17075, 14400, 12800, 9600)
    internal data class AudioPreroll(val present: Boolean, val configuration: ByteArray, val frames: Int)
    internal class PrerollTracker {
        private var initialized = false
        private val previous = ByteArray(285)
        /** Mirrors the pin's prefix comparison; state is committed only after decode. */
        fun expected(proof: AudioPreroll): Int {
            if (!proof.present || proof.configuration.isEmpty()) return 0
            val same = initialized && proof.configuration.indices.all { previous[it] == proof.configuration[it] }
            return if (same) 0 else proof.frames
        }
        fun commit(proof: AudioPreroll) {
            if (!proof.present) return
            if (proof.configuration.isNotEmpty() && !(initialized && proof.configuration.indices.all { previous[it] == proof.configuration[it] }))
                proof.configuration.copyInto(previous)
            initialized = true
        }
    }
    private fun config(bits: Bits): Profile? {
        fun escape(first: Int, second: Int, third: Int): Int {
            var value = bits.read(first)
            if (value == (1 shl first) - 1) {
                val next = bits.read(second); value += next
                if (next == (1 shl second) - 1 && third > 0) value += bits.read(third)
            }
            return value
        }
        fun hex(value: ByteArray) = value.joinToString("") { "%02x".format(it.toInt() and 255) }
        val rateIndex = bits.read(5)
        if (rateIndex !in 0..12 && rateIndex !in 15..27 && rateIndex != 31) return null
        val rate = if (rateIndex == 31) bits.read(24).takeIf { it > 0 } ?: return null else -(rateIndex + 1)
        val frameIndex = bits.read(3)
        if (frameIndex !in 0..4) return null
        val channels = bits.read(5)
        if (channels !in 1..2) return null
        val elementCount = escape(4, 8, 16) + 1
        if (elementCount !in 1..3) return null
        var audioPreroll = false; var drcConfig: String? = null; var noise = -1; var sbrConfig: String? = null
        repeat(elementCount) { index ->
            when (val element = bits.read(2)) {
                3 -> {
                    val type = escape(4, 8, 16); val length = escape(4, 8, 16)
                    if (bits.read(1) != 0 || bits.read(1) != 0) return null
                    when (type) {
                        3 -> { if (index != 0 || audioPreroll || length != 0) return null; audioPreroll = true }
                        4 -> { if (drcConfig != null || noise >= 0 || length !in 1..767) return null; drcConfig = hex(bits.bytes(length)) }
                        else -> return null
                    }
                }
                0, 1 -> {
                    if (index != elementCount - 1 || element != channels - 1 || noise >= 0 || bits.read(1) != 0) return null
                    noise = bits.read(1)
                    if (frameIndex > 1) {
                        val values = ArrayList<Int>()
                        repeat(3) { values.add(bits.read(1)) }
                        values.add(bits.read(4)); values.add(bits.read(4))
                        val extra1 = bits.read(1); val extra2 = bits.read(1)
                        values.add(extra1); values.add(extra2)
                        if (extra1 != 0) { values.add(bits.read(2)); values.add(bits.read(1)); values.add(bits.read(2)) }
                        if (extra2 != 0) { values.add(bits.read(2)); values.add(bits.read(2)); values.add(bits.read(1)); values.add(bits.read(1)) }
                        if (channels == 2 && bits.read(2) != 0) return null // MPS stereo requires its own layout proof.
                        sbrConfig = values.joinToString(",")
                    }
                }
                else -> return null
            }
        }
        if (noise < 0) return null
        var loudness: String? = null; var streamId: String? = null
        if (bits.read(1) != 0) {
            val count = escape(2, 4, 8) + 1
            if (count !in 1..2) return null
            repeat(count) {
                val type = escape(4, 8, 16); val length = escape(4, 8, 16)
                when (type) {
                    2 -> { if (loudness != null || length !in 1..768) return null; loudness = hex(bits.bytes(length)) }
                    7 -> { if (streamId != null || length != 2) return null; streamId = hex(bits.bytes(length)) }
                    else -> return null
                }
            }
        }
        if ((drcConfig == null) != (loudness == null)) return null
        return Profile(rate, frameIndex, channels, noise, audioPreroll, drcConfig, loudness, streamId, sbrConfig)
    }
    private fun asc(asc: ByteArray): Profile? {
        if (asc.size !in 2..4096) return null
        val b = Bits(asc)
        if (b.read(5) != 31 || b.read(6) != 10) return null
        val baseRateIndex = b.read(4)
        if (baseRateIndex in 13..14) return null
        val baseRate = if (baseRateIndex == 15) b.read(24) else rates[baseRateIndex]
        if (baseRate == 0) return null
        val baseChannels = b.read(4)
        val result = config(b) ?: return null
        return result.takeIf { baseChannels == it.channels && baseRate == it.sampleRateHz && b.paddingIsZero() }
    }
    fun inspect(asc: ByteArray): Profile? = try { asc(asc) } catch (_: IllegalArgumentException) { null }
    fun matches(asc: ByteArray): Boolean = inspect(asc) != null

    /**
     * AudioPreRoll carries a raw replacement UsacConfig and up to three embedded
     * decoder-only AUs. Prove the replacement keeps the exact supported
     * configuration and reject crossfade before libxaac receives the enclosing AU.
     */
    fun accessUnitPreroll(outer: Profile, accessUnit: ByteArray): AudioPreroll? {
      return try {
        if (!outer.audioPreroll) return AudioPreroll(false, ByteArray(0), 0)
        val b = Bits(accessUnit)
        b.read(1) // independency flag
        val present = b.read(1)
        if (present == 0) return AudioPreroll(false, ByteArray(0), 0)
        val defaultLength = b.read(1)
        if (defaultLength != 0) return null
        var length = b.read(8)
        if (length == 255) length = Math.addExact(length, b.read(16) - 2)
        if (length < 0 || length.toLong() * 8 > b.limit.toLong() - b.bit) return null
        val payloadEnd = b.bit.toLong() + length.toLong() * 8
        b.limit = payloadEnd.toInt()
        var configBytes = b.read(4)
        if (configBytes == 15) {
            val extra = b.read(4); configBytes += extra
            if (extra == 15) configBytes += b.read(8)
        }
        if (configBytes > 285 || b.bit.toLong() + configBytes.toLong() * 8 > payloadEnd) return null
        val configuration = b.bytes(configBytes)
        if (configBytes > 0) {
            val configBits = Bits(configuration)
            val replacement = config(configBits) ?: return null
            if (!configBits.paddingIsZero() || replacement != outer) return null
        }
        if (b.read(1) != 0) return null // applyCrossfade is not implemented by this profile.
        if (b.read(1) != 0) return null // apr_reserved
        var frames = b.read(2)
        if (frames == 3) frames += b.read(4)
        if (frames > 3) return null
        repeat(frames) {
            var size = b.read(16)
            if (size == 65535) size += b.read(16)
            b.skip(size.toLong() * 8)
            if (b.bit.toLong() > payloadEnd) return null
        }
        // The pinned in-band producer pads this enclosing payload to a byte
        // with at most seven zero bits; an extra byte is not padding.
        if (payloadEnd - b.bit !in 0L..7L || !b.paddingIsZero()) return null
        AudioPreroll(true, configuration, frames)
      } catch (_: IllegalArgumentException) { null } catch (_: ArithmeticException) { null }
    }
}
