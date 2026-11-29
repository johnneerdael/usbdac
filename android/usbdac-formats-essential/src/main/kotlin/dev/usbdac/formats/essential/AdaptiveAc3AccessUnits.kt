package dev.usbdac.formats.essential

import java.io.IOException
import java.math.BigInteger

/** Source-side AC-3 sample proof. A manifest/stream authority is still required to use it. */
internal class AdaptiveAc3AccessUnits(private val declaredRate: Int?, private val declaredChannels: Int?) {
    data class Unit(val bytes: ByteArray, val timeUs: Long, val rate: Int, val channels: Int, val frames: Int,
        val originUs: Long, val firstFrame: Long)
    private data class Configuration(val rate: Int, val channels: Int, val bsid: Int, val mode: Int, val lfe: Int)
    private var configuration: Configuration? = null
    private var firstTimeUs: Long? = null
    private var framesFromStart = 0L
    // Pinned Ac3Reader advances by floor(frame duration); fMP4 uses rational timestamps.
    // Keep both exact models until observed samples disambiguate them. PTS re-anchors
    // that do not follow either model need an actual source anchor receipt.
    private var timestampModels = 3

    /** Accepts one complete extractor sample; callers must separately own clear source provenance. */
    fun accept(bytes: ByteArray, timeUs: Long, supplemental: Boolean): Unit {
        if (supplemental) throw IOException("AC-3 supplemental data is not admitted")
        val frame = RawDolbyHeader.frame(bytes) ?: throw IOException("Invalid AC-3 sync frame")
        if (frame.codec != "ac3" || frame.bytes != bytes.size) throw IOException("Incomplete AC-3 access unit")
        val frequency = (bytes[4].toInt() and 255) ushr 6
        val bsid = (bytes[5].toInt() and 255) ushr 3
        val mode = (bytes[6].toInt() and 255) ushr 5
        var lfeBit = 51
        if (mode == 2) lfeBit += 2 else {
            if (mode and 1 != 0 && mode != 1) lfeBit += 2
            if (mode and 4 != 0) lfeBit += 2
        }
        val lfe = (bytes[lfeBit / 8].toInt() ushr (7 - lfeBit % 8)) and 1
        val rate = intArrayOf(48000, 44100, 32000)[frequency] shr (bsid - 8).coerceAtLeast(0)
        val channels = intArrayOf(2, 1, 2, 3, 3, 4, 4, 5)[mode] + lfe
        val current = Configuration(rate, channels, bsid, mode, lfe)
        if ((declaredRate != null && declaredRate > 0 && declaredRate != rate) ||
            (declaredChannels != null && declaredChannels > 0 && declaredChannels != channels) ||
            (configuration != null && configuration != current)) throw IOException("AC-3 configuration changed")
        val origin = firstTimeUs
        if (origin != null) {
            val frames = BigInteger.valueOf(framesFromStart)
            val exact = BigInteger.valueOf(origin).add(frames.multiply(BigInteger.valueOf(1_000_000)).divide(BigInteger.valueOf(rate.toLong())))
            val packetDuration = BigInteger.valueOf(1536L * 1_000_000 / rate)
            val reader = BigInteger.valueOf(origin).add(frames.divide(BigInteger.valueOf(1536)).multiply(packetDuration))
            val observed = BigInteger.valueOf(timeUs)
            var matching = 0
            if (observed == reader) matching = matching or 1
            if (observed == exact) matching = matching or 2
            timestampModels = timestampModels and matching
            if (timestampModels == 0) throw IOException("AC-3 timestamp anchor or discontinuity unsupported")
        }
        val nextFrames = try { Math.addExact(framesFromStart, 1536) } catch (_: ArithmeticException) {
            throw IOException("AC-3 timeline overflow")
        }
        val first = framesFromStart
        configuration = current
        if (origin == null) firstTimeUs = timeUs
        framesFromStart = nextFrames
        return Unit(bytes.copyOf(), timeUs, rate, channels, 1536, origin ?: timeUs, first)
    }
}
