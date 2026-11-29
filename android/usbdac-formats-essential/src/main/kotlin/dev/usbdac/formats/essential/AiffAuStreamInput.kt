package dev.usbdac.formats.essential

import androidx.media3.common.C
import dev.usbdac.media3.NativePcmNumericKind
import dev.usbdac.player.PlaybackRetirementRegistry
import dev.usbdac.player.PlaybackRetirementRegistryConsumer
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** AIFF/AU decoded through the same committed one-pass host. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class AiffAuStreamInput(private val host: NativeHostInput, private val prefix: ByteArray,
    private val compression: String, private val channels: Int, private val bits: Int, private val rate: Int,
    private val totalFrames: Long?, private val dataOffset: Long, private val dataBytes: Long?,
    private val formLength: Long?, private val backendId: String, mime: String, origin: String) :
    PreparedNativeAudioInput, PlaybackRetirementRegistryConsumer {
    private val contexts = NativeContextScope()
    override fun bindPlaybackRetirement(registry: PlaybackRetirementRegistry) = contexts.bindPlaybackRetirement(registry)
    private val ima = compression == "ima4"
    private val companded = compression == "alaw" || compression == "ulaw"
    private val floating = compression in setOf("fl32", "FL32")
    private val inputFrameBytes = channels * if (companded) 1 else bits / 8
    private val numeric = if (floating) NativePcmNumericKind.IEEE_FLOAT32 else NativePcmNumericKind.SIGNED_MSB_INT32
    override val descriptor = NativeBackendDescriptor(backendId, compression, mime, rate, channels, bits,
        totalFrames ?: C.TIME_UNSET, numeric, null, false, if (ima || companded) "lossy_decoded_integer" else "source_pcm_exact",
        "source_channel_order", 0, (1..channels).toList(),
        length = totalFrames?.let { NativeBackendLength.ExactKnown(it) } ?: NativeBackendLength.RenderBounded(Long.MAX_VALUE / inputFrameBytes),
        origin = origin, sourcePrecisionBits = if (floating || ima || companded) null else bits,
        engineVersion = if (ima || companded) "FFmpeg 9.1" else null, seekMethod = "UNAVAILABLE", requiresActivation = true)
    @Volatile private var cancelled = false
    private var active = false; private var ended = false; private var inputEof = false; private var frame = 0L
    private var position = 0L; private var retained = ByteArray(0); private var retainedOffset = 0
    private var decoder: NativeDecoder? = null
    private fun checkActive() { if (cancelled || host.isCancelled()) throw IOException("AIFF/AU stream cancelled") }
    private fun read(bytes: ByteArray, offset: Int, count: Int): Int {
        checkActive()
        val n = if (retainedOffset < retained.size) {
            val size = minOf(count, retained.size - retainedOffset)
            retained.copyInto(bytes, offset, retainedOffset, retainedOffset + size); retainedOffset += size; size
        } else host.read(bytes, offset, count)
        checkActive()
        if (n == 0 || n < -1 || n > count) throw IOException("Invalid AIFF/AU stream read")
        if (n > 0) position = Math.addExact(position, n.toLong())
        return n
    }
    private fun readFully(bytes: ByteArray, start: Int = 0) {
        var offset = start
        while (offset < bytes.size) {
            val n = read(bytes, offset, bytes.size - offset)
            if (n == -1) throw IOException("AIFF/AU stream truncated")
            offset += n
        }
    }
    override fun activate() {
        checkActive(); check(!active)
        val actual = ByteArray(prefix.size); readFully(actual)
        if (!actual.contentEquals(prefix)) throw SourceChangedException("AIFF/AU stream prefix changed")
        retained = actual.copyOfRange(Math.toIntExact(dataOffset), actual.size); retainedOffset = 0; position = dataOffset
        if (ima || companded) {
            val codecName = when (compression) { "ima4" -> "adpcm_ima_qt"; "alaw" -> "pcm_alaw"; else -> "pcm_mulaw" }
            val codec = NativeDecoder.codecId(codecName)
            val align = channels * if (ima) 34 else 1
            val tag = if (formLength == null) { if (compression == "alaw") 27 else 1 }
                else when (compression) { "ima4" -> 0x34616d69; "alaw" -> 0x77616c61; else -> 0x77616c75 }
            val wire = ByteBuffer.allocate(80).order(ByteOrder.LITTLE_ENDIAN).put("UFG2".toByteArray()).putInt(codec)
                .putInt(rate).putInt(channels).putInt(16).putInt(1).putInt(rate).putLong(totalFrames ?: -1)
                .putInt(0).putInt(1).putInt(align).putInt(if (ima) 16 else 8).putInt(-99).putInt(tag)
                .putInt(0).putInt(0).putLong(0).putInt(0).array()
            decoder = NativeDecoder.create(wire, contexts.registry)
        }
        active = true
    }
    override fun retireDecoder() { val old = decoder; decoder = null; active = false; retained = ByteArray(0); old?.close() }
    override fun reprepare() { throw IOException("AIFF/AU one-pass source cannot rewind") }
    override fun cancel() { cancelled = true }
    override fun close() = retireDecoder()
    override fun seek(targetFrame: Long, nextEpoch: Long): NativeSeekResult = throw NativeBackendFailure("seek_unavailable_source_access", false)
    override fun next(): NativeNormalizedBlock? {
        checkActive(); if (!active) throw IOException("AIFF/AU stream inactive"); if (ended) return null
        if (inputEof || totalFrames != null && frame == totalFrames) {
            decoder?.let { if (parseDecodedBlocks(it.decode(null), channels).isNotEmpty()) throw IOException("Unexpected AIFF/AU decoder tail") }
            if (formLength != null) finishAiff()
            ended = true; return null
        }
        val requested = if (ima) 64 else if (totalFrames == null) 2048 else minOf(2048L, totalFrames - frame).toInt()
        val bytes = ByteArray(if (ima) channels * 34 else Math.multiplyExact(requested, inputFrameBytes))
        var used = 0
        while (used < bytes.size) {
            val n = read(bytes, used, bytes.size - used)
            if (n == -1) {
                if (totalFrames != null || ima || used % inputFrameBytes != 0) throw IOException("AIFF/AU sample truncated")
                inputEof = true; break
            }
            used += n
        }
        if (used == 0) {
            decoder?.let { if (parseDecodedBlocks(it.decode(null), channels).isNotEmpty()) throw IOException("Unexpected AU decoder tail") }
            ended = true
            return null
        }
        val count = if (ima) 64 else used / inputFrameBytes
        val raw = if (used == bytes.size) bytes else bytes.copyOf(used)
        val pcm = if (decoder != null) {
            val packet = ByteBuffer.allocate(32 + raw.size).order(ByteOrder.LITTLE_ENDIAN).put("UFP1".toByteArray())
                .putLong(frame).putLong(frame).putLong(count.toLong()).putInt(raw.size).put(raw).array()
            val decoded = parseDecodedBlocks(checkNotNull(decoder).decode(packet), channels)
            if (decoded.size != 1 || decoded[0].frames != count || decoded[0].pts != frame)
                throw IOException("AIFF/AU decoded frame geometry")
            ByteArray(decoded[0].pcm.remaining()).also(decoded[0].pcm.duplicate()::get)
        } else normalizeAiffPcm(raw, compression, bits)
        val first = frame; frame = Math.addExact(frame, count.toLong())
        return NativeNormalizedBlock(0, first, count, numeric, pcm, channels, NativeSpanProof.RenderedEngineSpan(first, count))
    }
    private fun finishAiff() {
        val total = checkNotNull(totalFrames)
        val consumed = if (ima) Math.multiplyExact(total / 64, channels * 34L) else Math.multiplyExact(total, inputFrameBytes.toLong())
        val extra = checkNotNull(dataBytes) - consumed
        if (extra < 0) throw IOException("AIFF sample extent")
        fun skip(count: Long) {
            var left = count
            while (left > 0) { val bytes = ByteArray(minOf(left, 8192).toInt()); readFully(bytes); left -= bytes.size }
        }
        skip(extra)
        var headerOffset = 12
        while (headerOffset + 8 <= prefix.size) {
            val kind = String(prefix, headerOffset, 4, Charsets.ISO_8859_1)
            val length = AiffAuStreamProbe.u32(prefix, headerOffset + 4)
            if (kind == "SSND") { skip(length and 1); break }
            headerOffset = Math.toIntExact(Math.addExact(headerOffset + 8L, Math.addExact(length, length and 1)))
        }
        var chunks = 0; var metadataBytes = 0L
        while (position < checkNotNull(formLength)) {
            if (++chunks > 64 || formLength - position < 8) throw IOException("AIFF trailing chunk bounds")
            val header = ByteArray(8); readFully(header)
            val kind = String(header, 0, 4, Charsets.ISO_8859_1)
            val size = AiffAuStreamProbe.u32(header, 4)
            if (kind !in setOf("NAME", "AUTH", "(c) ", "ANNO", "MARK", "INST", "COMT") ||
                size > 1048576 - metadataBytes || size + (size and 1) > formLength - position)
                throw IOException("AIFF trailing metadata unsupported")
            metadataBytes += size; skip(size + (size and 1))
        }
        if (position != formLength) throw IOException("AIFF FORM extent")
    }
}
