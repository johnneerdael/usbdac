package dev.usbdac.formats.essential

import dev.usbdac.media3.NativePcmNumericKind
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayDeque

/** The existing normalized backend worker owns this decoder and the one committed source lease. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class AacPreparedInput(private val input: AacIndexedInput, private val mime: String,
    private val decoderFactory: ((ByteArray) -> DecoderBackend)? = null) : PreparedNativeAudioInput, dev.usbdac.player.PlaybackRetirementRegistryConsumer {
    private val contexts = NativeContextScope()
    override fun bindPlaybackRetirement(registry: dev.usbdac.player.PlaybackRetirementRegistry) = contexts.bindPlaybackRetirement(registry)
    private val ledger = input.ledger
    override val descriptor = NativeBackendDescriptor("ffmpeg-aac-lc", "AAC-LC", mime, ledger.sampleRate, ledger.channels, 32,
        ledger.audibleFrames, NativePcmNumericKind.IEEE_FLOAT32, null, false, "lossy_decoded_float", "aac_channel_configuration", 0,
        (1..ledger.channels).toList(), origin = "AAC", sourcePrecisionBits = null, engineVersion = "FFmpeg 9.1",
        seekMethod = "RECREATE_REPLAY", requiresActivation = true)
    private var decoder: DecoderBackend? = null
    private var epoch = 0L
    private var target = 0L
    private var emitted = 0L
    private var eof = false
    private var ended = false
    @Volatile private var cancelled = false
    private var pending: NativeNormalizedBlock? = null
    private val frames = ArrayDeque<NativeFloatFrame>()
    override fun activate() { check(!cancelled && decoder == null); decoder = decoderFactory?.invoke(ledger.descriptor()) ?: NativeDecoder.create(ledger.descriptor(), contexts.registry) }
    override fun reprepare() { activate() }
    override fun retireDecoder() { decoder?.close(); decoder = null; frames.clear(); pending = null }
    override fun cancel() { cancelled = true }
    override fun close() { try { retireDecoder() } finally { input.close() } }
    override fun seek(targetFrame: Long, nextEpoch: Long): NativeSeekResult {
        if (cancelled || targetFrame !in 0..ledger.audibleFrames || nextEpoch < 0) throw IOException("AAC invalid seek")
        retireDecoder(); input.seek(0); epoch = nextEpoch; target = targetFrame; emitted = targetFrame
        eof = false; ended = targetFrame == ledger.audibleFrames
        if (!ended) {
            activate()
            val first = next() ?: throw IOException("AAC seek reached unexpected end")
            if (first.sourceFrameStart != targetFrame) throw IOException("AAC seek did not land on target")
            pending = first
        }
        if (cancelled) throw IOException("AAC cancelled")
        return NativeSeekResult(epoch, targetFrame, ended, "RECREATE_REPLAY")
    }
    override fun next(): NativeNormalizedBlock? {
        if (cancelled) throw IOException("AAC cancelled")
        if (ended) return null
        pending?.let { pending = null; return it }
        while (true) {
            if (cancelled) throw IOException("AAC cancelled")
            while (frames.isNotEmpty()) {
                val frame = frames.removeFirst(); val codedEnd = Math.addExact(frame.pts, frame.frames.toLong())
                val start = maxOf(frame.pts, ledger.audibleStart + target)
                val end = minOf(codedEnd, ledger.audibleStart + ledger.audibleFrames)
                if (end <= start) continue
                val outputStart = start - ledger.audibleStart
                if (outputStart != emitted) throw IOException("AAC decoded timing discontinuity")
                val count = (end - start).toInt(); val offset = (start - frame.pts).toInt() * ledger.channels * 4
                val data = frame.bytes.copyOfRange(offset, offset + count * ledger.channels * 4)
                emitted += count
                return NativeNormalizedBlock(epoch, outputStart, count, NativePcmNumericKind.IEEE_FLOAT32, data,
                    ledger.channels, NativeSpanProof.RenderedEngineSpan(outputStart, count))
            }
            if (eof) {
                if (emitted != ledger.audibleFrames) throw IOException("AAC decoded interval incomplete")
                ended = true; return null
            }
            val packet = input.nextPacket()
            val wire = packet?.let {
                ByteBuffer.allocate(32 + it.payload.size).order(ByteOrder.LITTLE_ENDIAN).put("UFP1".toByteArray())
                    .putLong(it.codedStart).putLong(it.codedStart).putLong(it.codedFrames.toLong()).putInt(it.payload.size).put(it.payload).array()
            }
            val decoded = checkNotNull(decoder) { "AAC decoder not activated" }.decode(wire)
            if (cancelled) throw IOException("AAC cancelled")
            if (packet == null) eof = true
            frames.addAll(parseNativeFloatFrames(decoded, ledger.channels))
        }
    }
}
