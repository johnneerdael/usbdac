package dev.usbdac.formats.essential

import dev.usbdac.media3.NativePcmNumericKind
import dev.usbdac.sourceio.OwnedLocalInputLease
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.ArrayDeque

/** Bounded core-only DTS frame stream from an already admitted WAVE payload. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class DtsWaveInput(private val owner: OwnedLocalInputLease, private val dataStart: Long, private val dataBytes: Long,
    private val first: DtsWaveCarrier.Header, private val prefixLength: Int, digest: ByteArray, private val cancelledByHost: () -> Boolean) : PreparedNativeAudioInput, dev.usbdac.player.PlaybackRetirementRegistryConsumer {
    private val contexts = NativeContextScope()
    override fun bindPlaybackRetirement(registry: dev.usbdac.player.PlaybackRetirementRegistry) = contexts.bindPlaybackRetirement(registry)
    private val receipt = owner.resourceReceipt(); private val prefixDigest = digest.copyOf()
    private val channels = if (first.audioMode == 0) 1 else 2
    private val rates = intArrayOf(0, 8000, 16000, 32000, 0, 0, 11025, 22050, 44100, 0, 0, 12000, 24000, 48000, 96000, 192000)
    private val rate = rates.getOrElse(first.sampleRateCode) { 0 }
    init {
        require(first.audioMode in 0..4 && first.lfe == 0 && rate > 0 && first.blocks in 8..128 && first.blocks % 8 == 0)
        require(dataStart >= 0 && dataBytes > 0 && dataStart <= owner.grantedLength() && dataBytes <= owner.grantedLength() - dataStart)
        require(first.offset >= 0 && first.wireLength > 0 && first.offset.toLong() + first.wireLength <= dataBytes)
        require(prefixLength in 1..262144 && prefixLength.toLong() <= owner.grantedLength() && prefixDigest.size == 32)
    }
    private val maxFrames = minOf(48000L * 86400 * 4, Math.multiplyExact(dataBytes / 96 + 1, 4096L))
    override val descriptor = NativeBackendDescriptor("ffmpeg-dts-wave", "DTS core", "audio/vnd.dts", rate, channels, 32,
        androidx.media3.common.C.TIME_UNSET, NativePcmNumericKind.IEEE_FLOAT32, null, false, "lossy_decoded_float", "dca_core_header", 0,
        (1..channels).toList(), length = NativeBackendLength.RenderBounded(maxFrames), origin = "DTS", sourcePrecisionBits = null,
        engineVersion = "FFmpeg 9.1", seekMethod = "BOUNDED_REPLAY", requiresActivation = true)
    @Volatile private var cancelled = false
    private var decoder: NativeDecoder? = null; private var epoch = 0L; private var encoded = 0L; private var decodedThrough = 0L; private var emitted = 0L
    private var cursor = first.offset.toLong(); private var eof = false; private var ended = false; private var target = 0L
    private var replayDeadline = 0L; private var replayBytes = 0L; private var pending: NativeNormalizedBlock? = null
    private val frames = ArrayDeque<NativeFloatFrame>()
    private fun active() {
        if (cancelled || cancelledByHost() || owner.isCancelled()) throw IOException("DTS carrier cancelled")
        if (replayDeadline != 0L && android.os.SystemClock.elapsedRealtime() > replayDeadline) throw IOException("DTS seek deadline")
        owner.validateIdentity(); if (owner.resourceReceipt() != receipt) throw SourceChangedException("DTS carrier owner changed")
    }
    private fun read(position: Long, size: Int): ByteArray {
        if (position < 0 || size < 0 || position > owner.grantedLength() || size.toLong() > owner.grantedLength() - position) throw IOException("DTS source extent")
        val bytes = ByteArray(size); var done = 0
        while (done < size) {
            active(); val n = owner.readAt(position + done, bytes, done, size - done); active()
            if (n <= 0 || n > size - done) throw IOException("DTS source truncated")
            done += n
            if (replayDeadline != 0L) { replayBytes += n; if (replayBytes > 32L * 1024 * 1024) throw IOException("DTS seek byte budget") }
        }
        return bytes
    }
    private fun verify() { active(); val actual = MessageDigest.getInstance("SHA-256").digest(read(0, prefixLength)); active(); if (!MessageDigest.isEqual(actual, prefixDigest)) throw SourceChangedException("DTS carrier prefix changed") }
    override fun activate() {
        verify(); check(decoder == null)
        val id = NativeDecoder.codecId("dts")
        val config = ByteBuffer.allocate(80).order(ByteOrder.LITTLE_ENDIAN).put("UFG2".toByteArray())
            .putInt(id).putInt(rate).putInt(channels).putInt(32).putInt(1).putInt(rate).putLong(-1)
            .putInt(0).putInt(2).putInt(0).putInt(0).putInt(-99).putInt(0).putInt(0).putInt(0).putLong(0).putInt(0).array()
        decoder = NativeDecoder.create(config, contexts.registry)
    }
    override fun retireDecoder() { decoder?.close(); decoder = null; frames.clear(); pending = null }
    override fun reprepare() { encoded = 0; decodedThrough = 0; emitted = 0; target = 0; cursor = first.offset.toLong(); eof = false; ended = false; activate() }
    override fun cancel() { cancelled = true }
    override fun close() = retireDecoder()
    override fun seek(targetFrame: Long, nextEpoch: Long): NativeSeekResult {
        if (targetFrame < 0 || targetFrame > rate.toLong() * 2 || nextEpoch < 0) throw IOException("DTS seek requires unqualified long replay")
        retireDecoder(); verify(); epoch = nextEpoch; target = targetFrame; emitted = targetFrame; encoded = 0; decodedThrough = 0; cursor = first.offset.toLong(); eof = false; ended = false
        replayDeadline = android.os.SystemClock.elapsedRealtime() + 2000; replayBytes = 0
        try {
            activate(); val block = next() ?: return NativeSeekResult(epoch, decodedThrough, true, "BOUNDED_REPLAY")
            if (block.sourceFrameStart != targetFrame) throw IOException("DTS seek landing")
            pending = block
        } finally { replayDeadline = 0 }
        return NativeSeekResult(epoch, targetFrame, false, "BOUNDED_REPLAY")
    }
    override fun next(): NativeNormalizedBlock? {
        active(); if (ended) return null
        pending?.let { pending = null; return it }
        while (true) {
            active()
            while (frames.isNotEmpty()) {
                val frame = frames.removeFirst(); val end = Math.addExact(frame.pts, frame.frames.toLong())
                if (frame.pts != decodedThrough || end > encoded) throw IOException("DTS decoded frame bounds")
                decodedThrough = end
                val start = maxOf(frame.pts, target)
                if (end <= start) continue
                if (start != emitted) throw IOException("DTS decoded frame discontinuity")
                val count = (end - start).toInt(); val offset = (start - frame.pts).toInt() * channels * 4
                val bytes = frame.bytes.copyOfRange(offset, offset + count * channels * 4); emitted += count
                return NativeNormalizedBlock(epoch, start, count, NativePcmNumericKind.IEEE_FLOAT32, bytes, channels, NativeSpanProof.RenderedEngineSpan(start, count))
            }
            if (eof) {
                if (decodedThrough != encoded || (decodedThrough >= target && emitted != decodedThrough)) throw IOException("DTS decoded interval incomplete")
                ended = true; return null
            }
            val left = dataBytes - cursor
            val packet = if (left == 0L) null else {
                if (left < 18) {
                    if (left > 3 || read(dataStart + cursor, left.toInt()).any { it != 0.toByte() }) throw IOException("DTS carrier trailing data")
                    cursor = dataBytes; null
                } else {
                    val headerBytes = if (first.packing == DtsWaveCarrier.Packing.BE14 || first.packing == DtsWaveCarrier.Packing.LE14) 22 else 18
                    if (left < headerBytes) throw IOException("DTS frame header truncated")
                    val h = DtsWaveCarrier.inspectFrame(read(dataStart + cursor, headerBytes), first.packing) ?: throw IOException("DTS frame header invalid")
                    if (h.sampleRateCode != first.sampleRateCode || h.audioMode != first.audioMode || h.lfe != 0 || h.wireLength.toLong() > left) throw IOException("DTS frame geometry changed")
                    val payload = read(dataStart + cursor, h.wireLength); cursor += h.wireLength
                    val samples = h.blocks * 32; if (encoded > maxFrames - samples) throw IOException("DTS duration bound")
                    ByteBuffer.allocate(32 + payload.size).order(ByteOrder.LITTLE_ENDIAN).put("UFP1".toByteArray())
                        .putLong(encoded).putLong(encoded).putLong(samples.toLong()).putInt(payload.size).put(payload).array().also { encoded += samples }
                }
            }
            val result = checkNotNull(decoder).decode(packet); active(); if (packet == null) eof = true
            frames.addAll(parseNativeFloatFrames(result, channels))
        }
    }
}
