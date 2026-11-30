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
import dev.usbdac.player.EncodedPcmOccurrenceStream
import dev.usbdac.media3.NativePcmNumericKind
import dev.usbdac.player.PlaybackRetirementRegistry
import dev.usbdac.player.UsacEncodedStreamAuthority
import java.io.IOException
import java.nio.ByteBuffer
import java.util.ArrayDeque
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Adapts the selected encoded stream into the existing bounded normalized renderer. */
@UnstableApi
internal class UsacEncodedRenderer(
    private val expectedFormat: Format,
    private val expectedStream: SampleStream,
    private val authority: UsacEncodedStreamAuthority,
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
    private val executor = Executors.newSingleThreadExecutor { task -> Thread(task, "usbdac-usac-encoded").apply { isDaemon = true } }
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
    @Volatile private var adapter: UsacEncodedPcmInput? = null
    private var workActive = false
    private var activated = false
    private var sourceEnded = false
    private var finalStream = false
    private var finishStarted = false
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
        val occurrence = (stream as? EncodedPcmOccurrenceStream)?.encodedPcmOccurrence() ?: error("USAC occurrence unavailable")
        check(occurrence == expectedOccurrence && occurrence.periodId == expectedPeriod)
        this.occurrence = occurrence
        epoch = occurrence.seekGeneration
        val input = UsacEncodedPcmInput.admit(expectedFormat, stream, authority, epoch, 0, retirement)
            ?: error("USAC source proof changed before activation")
        val backend = NativeBackendDescriptor("libxaac-usac", "USAC", "audio/mp4a-latm", 0, 0, 24, C.TIME_UNSET,
            NativePcmNumericKind.SIGNED_MSB_INT32, null, false, "decoded_pcm", "decoder_channel_order", 0, emptyList(),
            length = NativeBackendLength.RenderBounded(Long.MAX_VALUE / 8), origin = "USAC", sourcePrecisionBits = null,
            engineVersion = "libxaac-2fbadd57", settingsIdentity = UsacMetadataFreeProfile.inspect(expectedFormat.initializationData.single())?.requestedIdentity
                ?: error("USAC profile changed before renderer activation"),
            seekMethod = "SOURCE_RESTART", requiresActivation = true, deferredFormat = true)
        val retirementGate = BackendRetirementGate(lock) { synchronized(lock) { lock.notifyAll() } }
        val queue = NormalizedPcmSampleStream(backend, occurrence, retirementGate, initialEpoch = epoch)
        gate = retirementGate; pcm = queue; adapter = input
        ticket = retirement?.register("NATIVE_DECODER_WORKER", admissionEpoch)
        enabled = true; initialResetPending = true; authorizedInitialPositionUs = positionUs; streamOffsetUs = offsetUs
        try {
            delegate.enable(configuration, arrayOf(queue.trackFormat()), queue, positionUs, joining, mayRenderStartOfStream,
                startPositionUs, offsetUs, mediaPeriodId)
            if (!submit { input.activate(); synchronized(lock) { activated = true } })
                throw IOException("USAC worker unavailable")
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
        throw IllegalStateException("USAC encoded replacement requires a new source-authorized restart")
    }
    override fun resetPosition(positionUs: Long, sampleStreamIsResetToKeyFrame: Boolean) {
        if (initialResetPending && positionUs == authorizedInitialPositionUs && authority.receipt.isCurrent()) {
            initialResetPending = false
            delegate.resetPosition(positionUs, sampleStreamIsResetToKeyFrame)
            return
        }
        adapter?.invalidate()
        pcm?.fail(epoch, IOException("USAC seek requires a new source-authorized restart"))
        delegate.resetPosition(positionUs, sampleStreamIsResetToKeyFrame)
    }
    private fun fail(error: Throwable) {
        val problem = if (error is IOException) error else IOException("USAC encoded renderer failed", error)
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
                    if ((expectedStream as? EncodedPcmOccurrenceStream)?.encodedPcmOccurrence() != expectedOccurrence)
                        throw IOException("USAC occurrence changed before publication")
                    checkNotNull(adapter).checkBeforePublish()
                } catch (failure: Throwable) { fail(failure); ready.clear(); break }
                if (!queue.offerDynamic(epoch, block)) break
                ready.removeFirst(); lastEndUs = block.endTimeUs
            }
        }
        val mayRead = synchronized(lock) { activated && !workActive && ready.isEmpty() && !closing }
        if (mayRead && sourceEnded && finalStream && !finishStarted) {
            finishStarted = true
            if (!submit {
                checkNotNull(adapter).finish()
                val end = synchronized(lock) { lastEndUs } ?: throw IOException("USAC ended before presentation output")
                if (!queue.finishDynamic(epoch, end)) throw IOException("USAC EOS rejected")
                synchronized(lock) { activated = false }
            }) fail(IOException("USAC drain worker unavailable"))
        } else if (mayRead && !sourceEnded) {
            try {
                buffer.clear(); holder.clear()
                when (expectedStream.readData(holder, buffer, 0)) {
                    C.RESULT_FORMAT_READ -> {
                        val f = holder.format ?: throw IOException("USAC format unavailable")
                        if (holder.drmSession != null || f.drmInitData != null || f.cryptoType != C.CRYPTO_TYPE_NONE ||
                            f.sampleMimeType != expectedFormat.sampleMimeType || f.initializationData.size != 1 ||
                            !f.initializationData[0].contentEquals(expectedFormat.initializationData.single()))
                            throw IOException("USAC source format or protection changed")
                    }
                    C.RESULT_BUFFER_READ -> if (buffer.isEndOfStream) sourceEnded = true else {
                        if (buffer.isEncrypted || buffer.waitingForKeys || buffer.hasSupplementalData())
                            throw IOException("Protected or supplemental USAC sample unsupported")
                        val data = buffer.data ?: throw IOException("USAC access unit is empty")
                        data.flip(); if (!data.hasRemaining() || data.remaining() > 1024 * 1024) throw IOException("Invalid USAC AU size")
                        val bytes = ByteArray(data.remaining()).also(data::get)
                        val proof = checkNotNull(adapter).captureConsumedProof()
                        val timeUs = buffer.timeUs
                        // Media3 1.11 determines decode-only from output time versus the last reset position.
                        val decodeOnly = Math.addExact(timeUs, streamOffsetUs) < authorizedInitialPositionUs
                        if (!submit {
                                val blocks = checkNotNull(adapter).consume(bytes, timeUs, false, decodeOnly, proof)
                                synchronized(lock) { ready.addAll(blocks) }
                            }) throw IOException("USAC worker unavailable")
                    }
                    C.RESULT_NOTHING_READ -> expectedStream.maybeThrowError()
                    else -> throw IOException("Unexpected USAC stream result")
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
                    adapter?.close(); adapter = null; pcm?.close(); pcm = null
                    if (requested != null) retirementGate.acknowledge(requested) else retirementGate.acknowledgeFinalClose(owner)
                }
                catch (failure: Throwable) { retirementFailed = true; ticket?.failed("USAC encoded worker retirement failed"); fail(failure) }
                finally { executor.shutdown() }
            }
            Thread({
                try {
                    if (executor.awaitTermination(30, TimeUnit.SECONDS)) { if (!retirementFailed) ticket?.quiescent() }
                    else ticket?.failed("USAC encoded worker did not terminate")
                } catch (failure: InterruptedException) {
                    Thread.currentThread().interrupt(); ticket?.failed("USAC encoded worker retirement interrupted")
                }
            }, "usbdac-usac-retirement").apply { isDaemon = true; start() }
        } catch (failure: Throwable) { ticket?.failed("USAC encoded worker retirement failed"); fail(failure) }
    }
    override fun disable() { try { delegate.disable() } finally { enabled = false; beginRetirement() } }
    override fun release() { try { delegate.release() } finally { enabled = false; beginRetirement(); executor.shutdown() } }
}
