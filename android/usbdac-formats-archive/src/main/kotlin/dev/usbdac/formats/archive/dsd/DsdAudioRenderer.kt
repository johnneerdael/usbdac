package dev.usbdac.formats.archive.dsd

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.BaseRenderer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.MediaClock
import androidx.media3.exoplayer.RendererCapabilities
import dev.usbdac.SelectedOutput
import dev.usbdac.media3.*
import dev.usbdac.player.DsdEvidenceRenderer
import dev.usbdac.player.DsdPlaybackEvidence
import dev.usbdac.player.DsdTransportEvidence
import dev.usbdac.player.DsdOutputCounterEvidence
import dev.usbdac.player.RoutedDsdOutput
import dev.usbdac.player.RoutedDsdActivation
import dev.usbdac.player.RoutedDsdResource
import dev.usbdac.player.PlayerDsdBindingCarrier
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import dev.usbdac.OutputRetirementException
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

/** One router-owned DSD renderer; source I/O stays on the MediaPeriod loader. */
@OptIn(UnstableApi::class)
internal class DsdAudioRenderer(private val plan: DsdTransportPlan, private val route: RoutedDsdOutput,
    private val retirement: dev.usbdac.player.PlaybackRetirementRegistry? = null) : BaseRenderer(C.TRACK_TYPE_AUDIO), MediaClock, DsdEvidenceRenderer {
    private val holder = FormatHolder()
    private val input = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL)
    private var capability: DsdBlockStream? = null
    private var occurrence: NativePcmOccurrence? = null
    private var retirementSource: DsdBlockStream? = null
    private var retirementOccurrence: NativePcmOccurrence? = null
    private var descriptor: DsdStreamDescriptor? = null
    private var worker: Worker? = null
    private var held: DsdStreamBlock? = null
    private var reportKey: DsdOccurrenceKey? = null
    private var reportBound = false
    private var bindingDeadlineNs = 0L
    private var endOffered = false
    private var emptyEnd = false
    private var position = 0L
    @Volatile private var playing = false
    @Volatile private var retirementComplete = true
    private var activation: RoutedDsdActivation? = null
    private val receiptScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)
    override fun getName() = "usbdac-original-dsd"
    override fun supportsFormat(format: Format): Int = RendererCapabilities.create(when {
        format.sampleMimeType != ORIGINAL_DSD_MIME -> C.FORMAT_UNSUPPORTED_TYPE
        format.drmInitData != null || format.cryptoType != C.CRYPTO_TYPE_NONE -> C.FORMAT_UNSUPPORTED_DRM
        else -> C.FORMAT_HANDLED
    })
    override fun supportsMixedMimeTypeAdaptation() = RendererCapabilities.ADAPTIVE_NOT_SUPPORTED
    override fun getMediaClock(): MediaClock = this
    override fun onEnabled(joining: Boolean, mayRenderStartOfStream: Boolean) {
        activation = route.activation() ?: throw DsdSourceFailure("dsd_lease_unavailable"); retirementComplete = false
    }
    override fun onStarted() { playing = true }
    override fun onStopped() { playing = false }
    override fun onPositionReset(positionUs: Long, joining: Boolean, sampleStreamIsResetToKeyFrame: Boolean) {
        worker?.stop(); capability = null; occurrence = null; descriptor = null; held = null
        reportKey = null; reportBound = false; endOffered = false; emptyEnd = false; position = positionUs
    }
    override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
        try {
            val old = worker
            old?.failure?.let { throw it }
            if (old != null && old.finished && old.stopped) worker = null
            if (worker != null && worker?.stopped == true) return
            if (capability == null) {
                input.clear(); holder.clear()
                when (readSource(holder, input, 0)) {
                    C.RESULT_FORMAT_READ -> {
                        if (holder.format?.sampleMimeType != ORIGINAL_DSD_MIME) throw DsdSourceFailure("invalid_dsd_format")
                        val source = stream as? DsdBlockStream ?: throw DsdSourceFailure("dsd_stream_unavailable")
                        val current = source.nativeOccurrence() ?: throw DsdSourceFailure("dsd_occurrence_unavailable")
                        val info = source.dsdDescriptor(current) ?: throw DsdSourceFailure("dsd_descriptor_not_admitted")
                        if (!source.activateBackend(current)) throw DsdSourceFailure("dsd_activation_refused")
                        bindingDeadlineNs = System.nanoTime() + 5_000_000_000L
                        capability = source; occurrence = current; descriptor = info
                        retirementSource = source; retirementOccurrence = current
                    }
                    C.RESULT_NOTHING_READ -> return
                    else -> throw DsdSourceFailure("dsd_format_missing")
                }
            }
            val source = checkNotNull(capability); val current = checkNotNull(occurrence)
            if (source.nativeOccurrence() != current) throw DsdSourceFailure("stale_dsd_occurrence")
            if (!reportBound) {
                val reports = source as? DsdReportSource ?: throw DsdSourceFailure("dsd_report_unavailable")
                val sourceBinding = reports.dsdSourceBinding() ?: run {
                    stream?.maybeThrowError()
                    if (System.nanoTime() >= bindingDeadlineNs) throw DsdSourceFailure("dsd_activation_timeout")
                    return
                }
                val info = checkNotNull(descriptor)
                val key = DsdOccurrenceKey(current, sourceBinding.sourceIdentity, sourceBinding.sourceEpoch, plan.revision)
                if (sourceBinding.sourceIdentity != info.sourceIdentity || sourceBinding.sourceEpoch != current.seekGeneration + 1 || sourceBinding.planRevision != plan.revision ||
                    !reports.bindDsdOccurrence(key)) throw DsdSourceFailure("dsd_report_binding_refused")
                reportKey = key; reportBound = true
            }
            if (held == null && !endOffered) when (val item = source.pollDsdBlock(current)) {
                DsdBlockRead.Waiting -> Unit
                DsdBlockRead.End -> {
                    // Let BaseRenderer observe the stream EOS even when Media3 hides the EOS
                    // buffer until this exact stream is marked final.
                    input.clear(); holder.clear(); readSource(holder, input, 0)
                    if (worker == null) { emptyEnd = true; endOffered = true }
                    else if (worker?.end() == true) endOffered = true
                }
                is DsdBlockRead.Failure -> throw DsdSourceFailure(item.reason)
                is DsdBlockRead.Block -> held = item.value
            }
            val block = held
            if (block != null) {
                if (worker == null) {
                    val lease = checkNotNull(activation)
                    val resource = lease.reserveResource() ?: throw DsdSourceFailure("dsd_lease_unavailable")
                    val workerTicket = try { retirement?.register("DSD_OUTPUT_WORKER") } catch (failure: Throwable) { resource.released(); throw failure }
                    val outputTicket = try { retirement?.register("DSD_SELECTED_OUTPUT") } catch (failure: Throwable) {
                        workerTicket?.notApplicable(); resource.released(); throw failure
                    }
                    val created = Worker(checkNotNull(descriptor), block.firstSourceBit, streamOffsetUs, lease, resource, workerTicket, outputTicket)
                    try { created.start() } catch (failure: Throwable) {
                        workerTicket?.notApplicable(); outputTicket?.notApplicable(); resource.released(); throw failure
                    }
                    worker = created
                }
                if (worker?.offer(block) == true) held = null
            }
            worker?.let { position = maxOf(position, it.positionUs) }
        } catch (failure: Exception) {
            throw createRendererException(failure, holder.format, PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED)
        }
    }
    override fun isReady(): Boolean = emptyEnd || worker?.ready == true || isSourceReady
    override fun isEnded(): Boolean = emptyEnd || (endOffered && worker?.drained == true)
    override fun getPositionUs(): Long = position
    override fun setPlaybackParameters(playbackParameters: PlaybackParameters) {
        require(playbackParameters == PlaybackParameters.DEFAULT) { "DSD transport requires normal speed and pitch" }
    }
    override fun getPlaybackParameters(): PlaybackParameters = PlaybackParameters.DEFAULT
    override fun onDisabled() {
        playing = false
        val lease = activation; activation = null
        val old = worker; old?.stop()
        val source = retirementSource; val identity = retirementOccurrence
        retirementSource = null; retirementOccurrence = null
        val requested = source != null && identity != null && source.requestBackendRetirement(identity)
        capability = null; occurrence = null; descriptor = null; held = null
        receiptScope.launch {
            while (old != null && (!old.finished || !old.retirementSafe)) {
                if (old.finished && old.failure != null && !old.retirementAwaitingReceipt) return@launch
                kotlinx.coroutines.delay(5)
            }
            if (source != null && identity != null) {
                if (!requested) return@launch
                while (!source.backendRetired(identity)) { kotlinx.coroutines.delay(5) }
                if (source.claimBackendHandoff(identity) != NativeBackendHandoff.CLAIMED) return@launch
            }
            retirementComplete = true; lease?.ownerRetired()
        }
    }
    override fun dsdEvidence(): DsdPlaybackEvidence? {
        val key = reportKey ?: return null
        val original = (capability as? DsdReportSource)?.originalDsd(key) ?: return null
        val current = worker
        return DsdPlaybackEvidence(key, original, current?.transport, current?.counter, current?.drained == true || emptyEnd)
    }
    fun isRetired(): Boolean = retirementComplete

    private sealed interface Command { data class Data(val block: DsdStreamBlock) : Command; data object End : Command }
    private inner class Worker(private val info: DsdStreamDescriptor, private val firstBit: Long, private val offsetUs: Long,
        private val lease: RoutedDsdActivation, private val resource: RoutedDsdResource,
        private val workerTicket: dev.usbdac.player.PlaybackRetirementTicket?,
        private val outputTicket: dev.usbdac.player.PlaybackRetirementTicket?) {
        private val queue = ArrayBlockingQueue<Command>(2)
        private val cancel = AtomicBoolean(false)
        @Volatile var ready = false; private set
        @Volatile var drained = false; private set
        @Volatile var finished = false; private set
        @Volatile var stopped = false; private set
        @Volatile var failure: Throwable? = null; private set
        @Volatile var retirementSafe = false; private set
        @Volatile var retirementAwaitingReceipt = false; private set
        @Volatile var positionUs = position; private set
        @Volatile var transport: DsdTransportEvidence? = null; private set
        @Volatile var counter: DsdOutputCounterEvidence? = null; private set
        fun start() { Thread(::run, "usbdac-dsd-output").start() }
        fun offer(block: DsdStreamBlock) = queue.offer(Command.Data(block))
        fun end() = queue.offer(Command.End)
        fun stop() { stopped = true; cancel.set(true); workerTicket?.releaseRequested() }
        private fun run() {
            var output: SelectedOutput? = null
            var receiptOwned = false
            try {
                if (!lease.mayWrite()) { outputTicket?.notApplicable(); return }
                val carrier = lease as? PlayerDsdBindingCarrier
                val result = DsdOutputController(plan, carrier?.playerDsdBinding, carrier?.playerDsdActivationToken).open(info, firstBit)
                val selected = result.first
                output = selected
                val layout = result.second
                val permutation = layout.wireToSource
                val wireFormat = layout.wireFormat
                transport = DsdTransportEvidence(layout.target.name, info.bitRateHz, wireFormat.sampleRate, wireFormat.subslotBytes,
                    layout.wireChannels.map { it.position }, permutation)
                var acceptedFrames = 0L
                if (!lease.mayWrite() || cancel.get()) return
                selected.pause()
                ready = true
                var started = false
                var nextBit = firstBit
                fun service() {
                    if (playing != started) { if (playing) selected.play() else selected.pause(); started = playing }
                    val played = selected.playedFrames
                    if (played in 0..acceptedFrames && acceptedFrames <= (info.validBitsPerChannel - firstBit) / 8) {
                        positionUs = timeline(firstBit, played, info.bitRateHz, offsetUs)
                        counter = DsdOutputCounterEvidence(acceptedFrames, played, info.bitRateHz / 8)
                    } else counter = null
                }
                loop@ while (!cancel.get() && lease.mayWrite()) {
                    service()
                    when (val command = queue.poll(10, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                        null -> Unit
                        Command.End -> {
                            selected.drain()
                            while (!cancel.get() && lease.mayWrite() && !selected.isDrained) { service(); Thread.sleep(5) }
                            if (!cancel.get() && lease.mayWrite() && selected.isDrained) { service(); drained = true }
                            break@loop
                        }
                        is Command.Data -> {
                            val block = command.block
                            if (block.firstBitInByte != 0 || block.validBitsPerChannel % 8 != 0L || block.firstSourceBit != nextBit)
                                throw DsdSourceFailure("incomplete_or_discontinuous_dsd_transport")
                            val original = block.bytes(); val bytes = ByteArray(original.remaining()); original.get(bytes)
                            val channels = info.positions.size
                            val wire = ByteArray(bytes.size)
                            for (frame in 0 until bytes.size / channels) for (lane in 0 until channels)
                                wire[frame * channels + lane] = bytes[frame * channels + permutation[lane]]
                            val buffer = ByteBuffer.wrap(wire)
                            while (buffer.hasRemaining() && !cancel.get() && lease.mayWrite()) {
                                service()
                                val before = buffer.position()
                                val used = try { selected.write(buffer) } finally {
                                    val consumed = buffer.position() - before
                                    if (consumed > 0) lease.outputAccepted(consumed.toLong())
                                }
                                if (used < 0 || used != buffer.position() - before || used % channels != 0) throw DsdSourceFailure("dsd_output_write")
                                if (used > 0) acceptedFrames = Math.addExact(acceptedFrames, (used / channels).toLong())
                                if (used == 0) Thread.sleep(5)
                            }
                            if (buffer.hasRemaining()) break@loop
                            nextBit = Math.addExact(nextBit, block.validBitsPerChannel)
                        }
                    }
                }
            } catch (error: Throwable) {
                failure = error
                if (output == null) outputTicket?.unknown("DSD output open disposition unavailable: ${error.javaClass.simpleName}")
            }
            finally {
                var closed = true
                if (output != null) outputTicket?.releaseRequested()
                try {
                    val carrier = lease as? PlayerDsdBindingCarrier
                    val selected = output
                    val binding = carrier?.playerDsdBinding
                    if (selected != null && binding != null) {
                        receiptOwned = true
                        val receipt = binding.retireOpened(selected, drained, carrier.playerDsdHasSuccessor(), carrier.playerDsdActivationToken)
                        retirementAwaitingReceipt = true
                        receiptScope.launch {
                            val terminal = receipt.first { it is dev.usbdac.UsbHostHandBack.Released || it is dev.usbdac.UsbHostHandBack.Detached || it is dev.usbdac.UsbHostHandBack.Failed }
                            if (terminal == dev.usbdac.UsbHostHandBack.Released || terminal is dev.usbdac.UsbHostHandBack.Detached && terminal.detail == null) {
                                retirementSafe = true; outputTicket?.quiescent(); resource.released()
                            } else { outputTicket?.failed("DSD USB hand-back failed: $terminal"); failure = failure ?: IllegalStateException("DSD USB hand-back failed") }
                            retirementAwaitingReceipt = false
                        }
                    } else if (selected == null && failure is DsdBoundOpenFailure) {
                        receiptOwned = true
                        when (val cleanup = (failure as DsdBoundOpenFailure).cleanup) {
                            dev.usbdac.PlayerOpenCleanup.NoResources -> { retirementSafe = true; outputTicket?.quiescent(); resource.released() }
                            is dev.usbdac.PlayerOpenCleanup.Receipt -> {
                                retirementAwaitingReceipt = true
                                receiptScope.launch {
                                    val terminal = cleanup.state.first { it is dev.usbdac.UsbHostHandBack.Released || it is dev.usbdac.UsbHostHandBack.Detached || it is dev.usbdac.UsbHostHandBack.Failed }
                                    if (terminal == dev.usbdac.UsbHostHandBack.Released || terminal is dev.usbdac.UsbHostHandBack.Detached && terminal.detail == null) {
                                        retirementSafe = true; outputTicket?.quiescent(); resource.released()
                                    } else outputTicket?.failed("DSD open cleanup failed: $terminal")
                                    retirementAwaitingReceipt = false
                                }
                            }
                            is dev.usbdac.PlayerOpenCleanup.Unresolved -> outputTicket?.unknown("DSD open cleanup unresolved")
                        }
                    } else { selected?.close(); if (selected != null) outputTicket?.quiescent() }
                }
                catch (error: Throwable) { outputTicket?.failed("DSD output close failed: ${error.javaClass.simpleName}"); failure = failure ?: error; closed = false }
                if (!receiptOwned) retirementSafe = closed && failure !is OutputRetirementException
                if (retirementSafe) resource.released()
                workerTicket?.releaseRequested(); workerTicket?.quiescent()
                finished = true
            }
        }
    }
    private fun timeline(firstBit: Long, playedFrames: Long, bitRate: Int, offsetUs: Long): Long {
        if (playedFrames < 0) return position
        return java.math.BigInteger.valueOf(playedFrames).multiply(java.math.BigInteger.valueOf(8)).add(java.math.BigInteger.valueOf(firstBit))
            .multiply(java.math.BigInteger.valueOf(1_000_000)).divide(java.math.BigInteger.valueOf(bitRate.toLong())).add(java.math.BigInteger.valueOf(offsetUs)).longValueExact()
    }
}
