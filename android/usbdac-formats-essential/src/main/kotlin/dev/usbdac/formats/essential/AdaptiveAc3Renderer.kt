package dev.usbdac.formats.essential

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RendererConfiguration
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SampleStream
import dev.usbdac.media3.NativePcmNumericKind
import dev.usbdac.player.PlaybackRetirementRegistry
import dev.usbdac.player.EncodedSourceStreamAuthority
import java.io.IOException
import java.nio.ByteBuffer
import java.util.ArrayDeque
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Adapts the selected encoded stream into the existing bounded normalized renderer. */
@UnstableApi
internal class AdaptiveAc3Renderer(
    private val expectedFormat: Format,
    private val expectedStream: SampleStream,
    private val authority: EncodedSourceStreamAuthority,
    private val expectedPeriod: MediaSource.MediaPeriodId,
    private val admissionEpoch: Long,
    private val expectedOccurrence: dev.usbdac.media3.NativePcmOccurrence,
    sink: AudioSink,
    private val retirement: PlaybackRetirementRegistry?,
    private val delegate: NativeAudioRenderer = NativeAudioRenderer(sink, { _, _, _ -> }, null, { true }, retirementRegistry = retirement),
) : Renderer by delegate, dev.usbdac.media3.NativeTerminalClockSource,
    dev.usbdac.media3.NativeDrainHandoffSource, dev.usbdac.media3.NativeFiniteStartSource,
    dev.usbdac.media3.NativePcmLayoutSource, dev.usbdac.media3.NativeDecodedPcmEvidenceSource,
    dev.usbdac.media3.NativeOriginalPrecisionSource {
    private val executor = Executors.newSingleThreadExecutor { task -> Thread(task, "usbdac-ac3-encoded").apply { isDaemon = true } }
    private val lock = Object()
    private val holder = FormatHolder()
    private var streamOffsetUs = 0L
    private class BoundedInput : DecoderInputBuffer(BUFFER_REPLACEMENT_MODE_DISABLED) {
        override fun ensureSpaceForWrite(length: Int) {
            val current = data
            val position = current?.position() ?: 0
            if (length < 0 || length > 1024 * 1024 - position)
                throw DecoderInputBuffer.InsufficientCapacityException(current?.capacity() ?: 0, length)
            val needed = position + length
            if (current != null && current.capacity() >= needed) return
            var capacity = maxOf(current?.capacity() ?: 0, 4096)
            while (capacity < needed) capacity = minOf(1024 * 1024, capacity * 2)
            val next = ByteBuffer.allocateDirect(capacity)
            current?.duplicate()?.apply { flip() }?.let(next::put)
            data = next
        }
        override fun resetSupplementalData(length: Int) {
            if (length != 0) throw DecoderInputBuffer.InsufficientCapacityException(0, length)
            super.resetSupplementalData(length)
        }
    }
    private val buffer = BoundedInput()
    private val ready = ArrayDeque<NativeDynamicPcmBlock>()
    private var gate: BackendRetirementGate? = null
    @Volatile private var pcm: NormalizedPcmSampleStream? = null
    @Volatile private var adapter: AdaptiveAc3Decoder? = null
    private var workActive = false
    private var activated = false
    private var sourceEnded = false
    private var finalStream = false
    private var finishStarted = false
    @Volatile private var drainComplete = false
    private var endQueued = false
    private var closing = false
    @Volatile private var retirementFailed = false
    private var lastEndUs: Long? = null
    private var epoch = 0L
    private var enabled = false
    private var initialResetPending = false
    private var authorizedInitialPositionUs = C.TIME_UNSET
    private var ticket: dev.usbdac.player.PlaybackRetirementTicket? = null
    private var occurrence: dev.usbdac.media3.NativePcmOccurrence? = null
    private val encodedCapabilities = object : RendererCapabilities by delegate.capabilities {
        override fun supportsFormat(format: Format): Int = RendererCapabilities.create(
            if (format == expectedFormat && format.drmInitData == null && format.cryptoType == C.CRYPTO_TYPE_NONE)
                C.FORMAT_HANDLED else C.FORMAT_UNSUPPORTED_SUBTYPE)
    }

    override fun getCapabilities(): RendererCapabilities = encodedCapabilities
    override fun nativeTerminalPosition() = delegate.nativeTerminalPosition()
    override fun nativeDrainHandoff() = delegate.nativeDrainHandoff()
    override fun nativeFiniteStartProof() = delegate.nativeFiniteStartProof()
    override fun nativeRequiresPresentationRetention() = delegate.nativeRequiresPresentationRetention()
    override fun nativePcmLayout() = delegate.nativePcmLayout()
    override fun decodedPcmEvidence() = delegate.decodedPcmEvidence()
    override fun originalPcmPrecision() = delegate.originalPcmPrecision()
    fun isDecoderRetired(): Boolean = !retirementFailed && executor.isTerminated && delegate.isDecoderRetired()

    override fun enable(configuration: RendererConfiguration, formats: Array<out Format>, stream: SampleStream,
        positionUs: Long, joining: Boolean, mayRenderStartOfStream: Boolean, startPositionUs: Long, offsetUs: Long,
        mediaPeriodId: MediaSource.MediaPeriodId) {
        check(stream === expectedStream && mediaPeriodId == expectedPeriod && formats.size == 1 && formats[0] == expectedFormat)
        val occurrence = expectedOccurrence
        check(occurrence.periodId == expectedPeriod && authority.ownsStream(stream) && authority.receipt.isCurrent())
        this.occurrence = occurrence
        epoch = occurrence.seekGeneration
        val eac3 = expectedFormat.sampleMimeType in setOf("audio/eac3", "audio/eac3-joc")
        val input = AdaptiveAc3Decoder(authority, stream, expectedFormat.sampleRate.takeIf { it > 0 }, expectedFormat.channelCount.takeIf { it > 0 }, retirement, eac3, checkNotNull(expectedFormat.sampleMimeType))
        val backend = NativeBackendDescriptor(if (eac3) "ffmpeg-adaptive-eac3" else "ffmpeg-adaptive-ac3", if (eac3) "E-AC-3 decoded channel presentation" else "AC-3", checkNotNull(expectedFormat.sampleMimeType), 0, 0, 32, C.TIME_UNSET,
            NativePcmNumericKind.IEEE_FLOAT32, null, false, "decoded_pcm_unverified", "decoder_frame_order", 0, emptyList(),
            length = NativeBackendLength.RenderBounded(Long.MAX_VALUE / 8), origin = "FFMPEG_DYNAMIC", sourcePrecisionBits = null,
            engineVersion = "FFmpeg 9.1", settingsIdentity = if (eac3) "adaptive-eac3:drc-disabled" else "adaptive-ac3:drc-disabled", seekMethod = "SOURCE_RESTART", requiresActivation = true, deferredFormat = true)
        val retirementGate = BackendRetirementGate(lock) { synchronized(lock) { lock.notifyAll() } }
        val queue = NormalizedPcmSampleStream(backend, occurrence, retirementGate, initialEpoch = epoch)
        gate = retirementGate; pcm = queue; adapter = input
        ticket = retirement?.register("NATIVE_DECODER_WORKER", admissionEpoch)
        enabled = true; initialResetPending = true; authorizedInitialPositionUs = positionUs; streamOffsetUs = offsetUs
        try {
            delegate.enable(configuration, arrayOf(queue.trackFormat()), queue, positionUs, joining, mayRenderStartOfStream,
                startPositionUs, offsetUs, mediaPeriodId)
            if (!submit { input.activate(); synchronized(lock) { activated = true } })
                throw IOException("AC-3 worker unavailable")
        } catch (failure: Throwable) {
            beginRetirement()
            throw failure
        }
    }
    override fun getStream(): SampleStream? = if (enabled) expectedStream else null
    override fun hasReadStreamToEnd(): Boolean = enabled && sourceEnded
    override fun getReadingPositionUs(): Long = if (enabled && sourceEnded) C.TIME_END_OF_SOURCE else delegate.readingPositionUs
    override fun setCurrentStreamFinal() { finalStream = true; delegate.setCurrentStreamFinal() }
    override fun replaceStream(formats: Array<out Format>, stream: SampleStream, startPositionUs: Long, offsetUs: Long,
        mediaPeriodId: MediaSource.MediaPeriodId) {
        adapter?.invalidate()
        throw IllegalStateException("AC-3 encoded replacement requires a new source-authorized restart")
    }
    override fun resetPosition(positionUs: Long, sampleStreamIsResetToKeyFrame: Boolean) {
        if (initialResetPending && positionUs == authorizedInitialPositionUs && authority.receipt.isCurrent()) {
            initialResetPending = false
            delegate.resetPosition(positionUs, sampleStreamIsResetToKeyFrame)
            return
        }
        adapter?.invalidate()
        pcm?.fail(epoch, IOException("AC-3 seek requires a new source-authorized restart"))
        delegate.resetPosition(positionUs, sampleStreamIsResetToKeyFrame)
    }
    private fun fail(error: Throwable) {
        val problem = if (error is IOException) error else IOException("AC-3 encoded renderer failed", error)
        pcm?.fail(epoch, problem)
    }
    private fun submit(block: () -> Unit): Boolean = synchronized(lock) {
        if (closing || workActive) return false
        workActive = true
        try {
            executor.execute {
                try { block() } catch (failure: Throwable) { fail(failure) }
                finally { synchronized(lock) { workActive = false; lock.notifyAll() } }
            }
            true
        } catch (failure: Throwable) { workActive = false; fail(failure); false }
    }
    override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
        initialResetPending = false
        val queue = pcm ?: return
        val retirementGate = gate
        if (retirementGate?.hasRequest() == true) beginRetirement()
        synchronized(lock) {
            while (ready.isNotEmpty()) {
                val block = ready.first()
                try {
                    if (block.originObligation != null) {
                        if (!block.originObligation.mayDeliver()) throw IOException("E-AC-3 owned origin cancelled")
                    } else if (!authority.receipt.isCurrent() || !authority.ownsStream(expectedStream))
                        throw IOException("AC-3 source changed before publication")
                } catch (failure: Throwable) { fail(failure); ready.forEach { it.originObligation?.cancelUntransferred() }; ready.clear(); break }
                if (!queue.offerDynamic(epoch, block)) break
                ready.removeFirst(); lastEndUs = block.endTimeUs
            }
        }
        if (drainComplete && !endQueued && synchronized(lock) { ready.isEmpty() && !workActive }) {
            val end = lastEndUs ?: throw IOException("AC-3 ended before presentation output")
            if (!queue.finishDynamic(epoch, end)) throw IOException("AC-3 EOS rejected")
            endQueued = true
            synchronized(lock) { activated = false }
        }
        val mayRead = synchronized(lock) { activated && !workActive && ready.isEmpty() && !closing }
        if (mayRead && sourceEnded && finalStream && !finishStarted) {
            finishStarted = true
            if (!submit {
                val drained = checkNotNull(adapter).finish(epoch)
                synchronized(lock) { ready.addAll(drained); drainComplete = true }
            }) fail(IOException("AC-3 drain worker unavailable"))
        } else if (mayRead && !sourceEnded) {
            try {
                buffer.clear(); holder.clear()
                when (expectedStream.readData(holder, buffer, 0)) {
                    C.RESULT_FORMAT_READ -> {
                        val f = holder.format ?: throw IOException("AC-3 format unavailable")
                        if (holder.drmSession != null || f.drmInitData != null || f.cryptoType != C.CRYPTO_TYPE_NONE ||
                            f.sampleMimeType != expectedFormat.sampleMimeType || f.encoderDelay != 0 || f.encoderPadding != 0)
                            throw IOException("AC-3 source format or protection changed")
                    }
                    C.RESULT_BUFFER_READ -> if (buffer.isEndOfStream) sourceEnded = true else {
                        if (buffer.isEncrypted || buffer.waitingForKeys || buffer.hasSupplementalData())
                            throw IOException("Protected or supplemental AC-3 sample unsupported")
                        val data = buffer.data ?: throw IOException("AC-3 access unit is empty")
                        data.flip(); if (!data.hasRemaining() || data.remaining() > 1024 * 1024) throw IOException("Invalid AC-3 AU size")
                        val bytes = ByteArray(data.remaining()).also(data::get)
                        val timeUs = buffer.timeUs
                        // Media3 1.11 determines decode-only from output time versus the last reset position.
                        val decodeOnly = Math.addExact(timeUs, streamOffsetUs) < authorizedInitialPositionUs
                        val proof = if (expectedFormat.sampleMimeType in setOf("audio/eac3", "audio/eac3-joc"))
                            (authority as? dev.usbdac.player.Eac3EncodedStreamAuthority)?.consumedEac3AccessUnit(expectedStream)
                                ?: throw IOException("eac3_source_proof_unavailable") else null
                        val origin = proof?.let {
                            (authority as? dev.usbdac.player.Eac3EncodedStreamAuthority)?.consumedEac3Origin(expectedStream)
                                ?: dev.usbdac.player.Eac3OwnedOrigin.capture(it)
                                ?: throw IOException("eac3_source_origin_unavailable")
                        }
                        if (!submit {
                                var blocks = emptyList<NativeDynamicPcmBlock>()
                                try {
                                    blocks = checkNotNull(adapter).decode(bytes, timeUs, false, decodeOnly, epoch, proof, origin)
                                    origin?.seal()
                                    synchronized(lock) { ready.addAll(blocks) }
                                } catch (failure: Throwable) {
                                    blocks.forEach { it.originObligation?.cancelUntransferred() }
                                    origin?.cancel()
                                    throw failure
                                }
                            }) { origin?.cancel(); throw IOException("AC-3 worker unavailable") }
                    }
                    C.RESULT_NOTHING_READ -> expectedStream.maybeThrowError()
                    else -> throw IOException("Unexpected AC-3 stream result")
                }
            } catch (failure: Throwable) { fail(failure) }
        }
        delegate.render(positionUs, elapsedRealtimeUs)
    }
    private fun beginRetirement() {
        val retirementGate = gate ?: return
        val requested = retirementGate.begin()
        val owner = requested ?: occurrence ?: return
        synchronized(lock) { if (closing) return; closing = true }
        ticket?.releaseRequested()
        try {
            executor.execute {
                try {
                    synchronized(lock) { ready.forEach { it.originObligation?.cancelUntransferred() }; ready.clear() }
                    adapter?.close(); adapter = null; pcm?.close(); pcm = null
                    if (requested != null) retirementGate.acknowledge(requested) else retirementGate.acknowledgeFinalClose(owner)
                }
                catch (failure: Throwable) { retirementFailed = true; ticket?.failed("AC-3 encoded worker retirement failed"); fail(failure) }
                finally { executor.shutdown() }
            }
            Thread({
                try {
                    if (executor.awaitTermination(30, TimeUnit.SECONDS)) { if (!retirementFailed) ticket?.quiescent() }
                    else ticket?.failed("AC-3 encoded worker did not terminate")
                } catch (failure: InterruptedException) {
                    Thread.currentThread().interrupt(); ticket?.failed("AC-3 encoded worker retirement interrupted")
                }
            }, "usbdac-ac3-retirement").apply { isDaemon = true; start() }
        } catch (failure: Throwable) { ticket?.failed("AC-3 encoded worker retirement failed"); fail(failure) }
    }
    override fun disable() { try { delegate.disable() } finally { enabled = false; beginRetirement() } }
    override fun release() { try { delegate.release() } finally { enabled = false; beginRetirement(); executor.shutdown() } }
}
