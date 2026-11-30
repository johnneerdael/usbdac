package dev.usbdac.formats.essential

import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.TrackGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.LoadingInfo
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.Loader
import java.io.IOException
import java.math.BigInteger
import java.util.concurrent.atomic.AtomicBoolean

/** One child period: demux/AVIO are touched only on its Media3 loader. */
@OptIn(UnstableApi::class)
internal class NativeMediaPeriod(private val upstream: NativeHostIo, private val candidate: NativeCandidate?, private val occurrence: dev.usbdac.media3.NativePcmOccurrence?, private val observation: dev.usbdac.media3.NativePcmObservationChannel?, private val prepared: PreparedNativeLease<NativeInput>? = null,
    private val backend: PreparedNativeLease<PreparedNativeAudioInput>? = null,
    private val retirementRegistry: dev.usbdac.player.PlaybackRetirementRegistry? = null, private val onDuration: (Long) -> Unit) : MediaPeriod, Loader.Callback<NativeMediaPeriod.Load> {
    private val loaderTicket = retirementRegistry?.register("NATIVE_PERIOD_LOADER")
    private val loader = try { Loader("usbdac-native-demux") } catch (failure: Throwable) {
        loaderTicket?.failed("native loader construction did not complete"); throw failure
    }
    private val handler = Handler(checkNotNull(Looper.myLooper()))
    private val lock = Object()
    private var callback: MediaPeriod.Callback? = null
    private var tracks = TrackGroupArray.EMPTY
    @Volatile private var stream: NativeQueueStream? = null
    private var descriptor: NativeDescriptor? = null
    private var backendDescriptor: NativeBackendDescriptor? = null
    private var prepareError: IOException? = null
    @Volatile private var released = false
    private var selected = false
    private val seeks = SeekRequestGate(lock)
    private val backendRetirement = BackendRetirementGate(lock) { synchronized(lock) { lock.notifyAll() } }
    @Volatile private var activeBackend: PreparedNativeAudioInput? = null
    @Volatile private var backendRetirementFailed = false
    private var finished = false
    private var bufferedUs = 0L
    @Volatile private var observedEndFrame: Long? = null
    private var discontinuity: Pair<Long, Long>? = null
    private var activationRequested: dev.usbdac.media3.NativePcmOccurrence? = null
    private var load: Load? = null

    override fun prepare(callback: MediaPeriod.Callback, positionUs: Long) {
        check(this.callback == null)
        this.callback = callback
        if (positionUs > 0) {
            if (!upstream.isSeekable()) { prepareError = IOException("Initial position requires seekable input"); return }
            synchronized(lock) { seeks.request(positionUs, null); bufferedUs = positionUs }
        }
        val task = Load()
        load = task
        loader.startLoading(task, this, 0)
    }
    override fun maybeThrowPrepareError() { prepareError?.let { throw it }; loader.maybeThrowError() }
    override fun getTrackGroups(): TrackGroupArray = tracks
    override fun selectTracks(selections: Array<out ExoTrackSelection?>, mayRetainStreamFlags: BooleanArray,
        streams: Array<SampleStream?>, streamResetFlags: BooleanArray, positionUs: Long): Long {
        val current = checkNotNull(stream)
        var chosen = false
        for (i in selections.indices) {
            if (selections[i] == null) streams[i] = null
            else {
                check(!chosen) { "Native period has one track" }
                chosen = true
                if (streams[i] !== current || !mayRetainStreamFlags[i]) { streams[i] = current; streamResetFlags[i] = true }
            }
        }
        var reset = false
        synchronized(lock) {
            if (chosen && !selected && positionUs > 0 && !seeks.hasPending()) {
                check(upstream.isSeekable()) { "Initial position requires seekable input" }
                seeks.request(positionUs, current); bufferedUs = positionUs; reset = true
            }
            selected = chosen; lock.notifyAll()
        }
        if (reset) {
            current.nativeOccurrence()?.let { if (observation?.offerSource(it, "seek_reset", "positionUs=$positionUs") == false) observation.fail("Seek event queue full") }
            publishDescriptor(current)
        }
        return positionUs
    }
    override fun discardBuffer(positionUs: Long, toKeyframe: Boolean) = Unit
    override fun readDiscontinuity(): Long = synchronized(lock) {
        val pending = discontinuity ?: return C.TIME_UNSET
        discontinuity = null
        if (stream?.generation() == pending.first) pending.second else C.TIME_UNSET
    }
    override fun seekToUs(positionUs: Long): Long {
        require(positionUs >= 0)
        if (!upstream.isSeekable()) return 0
        synchronized(lock) {
            val old = stream?.nativeOccurrence()
            old?.let { backendRetirement.cancel(it) }
            seeks.request(positionUs, stream); discontinuity = null; finished = false; bufferedUs = positionUs; lock.notifyAll()
            val normalized = stream as? NormalizedPcmSampleStream
            val after = normalized?.nativeOccurrence()
            if (old != null && after != null) seeks.associate(normalized.claimIntent(positionUs, old, after))
        }
        stream?.nativeOccurrence()?.let { if (observation?.offerSource(it, "seek_reset", "positionUs=$positionUs") == false) observation.fail("Seek event queue full") }
        stream?.let(::publishDescriptor)
        return positionUs
    }
    override fun getAdjustedSeekPositionUs(positionUs: Long, seekParameters: SeekParameters): Long = positionUs
    override fun getBufferedPositionUs(): Long = synchronized(lock) { if (finished) C.TIME_END_OF_SOURCE else bufferedUs }
    override fun getNextLoadPositionUs(): Long = synchronized(lock) { if (finished) C.TIME_END_OF_SOURCE else bufferedUs }
    override fun continueLoading(loadingInfo: LoadingInfo): Boolean = false // the sole owned loader runs until backpressure
    override fun isLoading(): Boolean = synchronized(lock) { !released && !finished && loader.isLoading }
    override fun reevaluateBuffer(positionUs: Long) = Unit
    fun release(onRetired: (Boolean) -> Unit = {}) {
        synchronized(lock) { if (released) return; released = true; selected = false; lock.notifyAll() }
        loaderTicket?.releaseRequested()
        val cleanup = CleanupAttempts { failure -> backendRetirementFailed = true; loaderTicket?.failed("native period cleanup failed: ${failure.javaClass.simpleName}") }
        cleanup.run { stream?.close() }
        cleanup.run { load?.cancelLoad() }
        cleanup.run { loader.release(Loader.ReleaseCallback {
            if (backendRetirementFailed) loaderTicket?.failed("native backend retirement failed") else loaderTicket?.quiescent()
            onRetired(!backendRetirementFailed)
        }) }
        cleanup.throwIfFailed()
    }
    override fun onLoadCompleted(loadable: Load, elapsedRealtimeMs: Long, loadDurationMs: Long) = Unit
    override fun onLoadCanceled(loadable: Load, elapsedRealtimeMs: Long, loadDurationMs: Long, released: Boolean) = Unit
    override fun onLoadError(loadable: Load, elapsedRealtimeMs: Long, loadDurationMs: Long, error: IOException, errorCount: Int): Loader.LoadErrorAction {
        (stream?.nativeOccurrence() ?: occurrence)?.let { if (observation?.offerSource(it, "native_failed", error.message?.take(1024) ?: "native input error") == false) observation.fail("Native error event queue full") }
        if (!released) { prepareError = error; stream?.fail(stream!!.generation(), error); callback?.onContinueLoadingRequested(this) }
        return Loader.DONT_RETRY_FATAL
    }
    private fun publishDescriptor(current: NativeQueueStream) {
        val native = descriptor
        val normalized = backendDescriptor
        if (normalized?.deferredFormat == true) return
        current.nativeOccurrence()?.let { occurrence ->
            val evidence = if (normalized != null) dev.usbdac.media3.NativePcmDescriptor(normalized.codec, if (normalized.origin == "WAVPACK") "WAVPACK" else normalized.codec.uppercase(), normalized.validBits, 32,
                normalized.sampleRate, normalized.channels, (normalized.length as? NativeBackendLength.ExactKnown)?.frames, 0, 0, "SOURCE", normalized.layoutEvidence,
                normalized.numericKind, normalized.floatNormExp, normalized.normalizationApplied, normalized.backendId, normalized.nativeMode,
                normalized.fidelity, normalized.channelIdentities, normalized.associationId, normalized.origin, normalized.sourcePrecisionBits,
                if (normalized.length is NativeBackendLength.ExactKnown) "EXACT_KNOWN" else "UNKNOWN_OR_ESTIMATE",
                (normalized.length as? NativeBackendLength.RenderBounded)?.maxFrames,
                (normalized.length as? NativeBackendLength.RenderBounded)?.estimatedDurationUs, normalized.engineVersion, normalized.settingsIdentity, normalized.seekMethod,
                normalized.sourceTracks, normalized.sourceSampleCount, normalized.sourceTitle)
            else {
            val info = native ?: return
            val validFrames = if (info.validFrames >= 0) info.validFrames else if (info.duration >= 0) {
                val scaled = BigInteger.valueOf(info.duration).multiply(BigInteger.valueOf(info.timeBaseNumerator.toLong()))
                    .multiply(BigInteger.valueOf(info.sampleRate.toLong()))
                val parts = scaled.divideAndRemainder(BigInteger.valueOf(info.timeBaseDenominator.toLong()))
                if (parts[1] == BigInteger.ZERO) runCatching { parts[0].longValueExact() }.getOrNull() else null
            } else null
            dev.usbdac.media3.NativePcmDescriptor(info.codec.name, info.container.name, info.validBits, 32,
                info.sampleRate, info.channels, validFrames, 0, info.remainder.toLong(),
                if (info.container == NativeContainer.CAF) "CAF_VALID_INTERVAL" else "SOURCE")
            }
            if (observation?.offerDescriptor(occurrence, evidence) == false) observation.fail("Descriptor event queue full")
        }
    }
    inner class Load : Loader.Loadable {
        private val cancelled = AtomicBoolean(false)
        private val lease = object : NativeHostIo {
            override fun read(bytes: ByteArray, offset: Int, count: Int): Int {
                if (isCancelled()) throw IOException("Input cancelled")
                val n = upstream.read(bytes, offset, count)
                if (isCancelled()) throw IOException("Input cancelled")
                return n
            }
            override fun seek(relative: Long) = upstream.seek(relative)
            override fun size() = upstream.size()
            override fun position() = upstream.position()
            override fun isSeekable() = upstream.isSeekable()
            override fun isCancelled() = cancelled.get() || upstream.isCancelled()
        }
        override fun cancelLoad() { cancelled.set(true); activeBackend?.cancel(); synchronized(lock) { lock.notifyAll() }; stream?.let { it.close() } }
        override fun load() {
            if (backend != null) {
                val source = backend.transfer()
                try { retirementRegistry?.let { (source as? dev.usbdac.player.PlaybackRetirementRegistryConsumer)?.bindPlaybackRetirement(it) } }
                catch (failure: Throwable) { try { source.close() } catch (close: Throwable) { failure.addSuppressed(close) }; throw failure }
                if (source is PreparedDsdAudioInput) loadOriginalDsd(source) else loadNormalized(source)
                return
            }
            val selectedCandidate = checkNotNull(candidate)
            (prepared?.transfer() ?: NativeInput.open(lease, selectedCandidate, registry = retirementRegistry)).use { input ->
                val bytes = input.descriptor()
                val info = NativeDescriptor.parse(bytes)
                if (info.codec != selectedCandidate.codec) throw NativeFormatException("Native codec changed after admission")
                if (info.waveMask != selectedCandidate.flacMask) throw NativeFormatException("Native layout changed after admission")
                val result = NativeSampleStream(bytes, occurrence?.copy(trackId = "native-stream:0"))
                handler.post {
                    if (!released && !cancelled.get()) {
                        descriptor = info; stream = result; tracks = TrackGroupArray(TrackGroup(result.trackFormat()))
                        if (info.duration >= 0) onDuration(toMicros(info.duration, info.timeBaseNumerator, info.timeBaseDenominator))
                        publishDescriptor(result)
                        callback?.onPrepared(this@NativeMediaPeriod)
                    } else result.close()
                }
                synchronized(lock) { while (!released && !cancelled.get() && !selected) lock.wait() }
                while (!cancelled.get()) {
                    synchronized(lock) { while (!released && !cancelled.get() && !selected) lock.wait() }
                    if (released || cancelled.get()) break
                    val claim = seeks.claim(result)
                    val seek = claim.positionUs
                    val token = claim.generation
                    if (seek != null) {
                        val target = BigInteger.valueOf(seek).multiply(BigInteger.valueOf(info.timeBaseDenominator.toLong()))
                            .divide(BigInteger.valueOf(info.timeBaseNumerator.toLong()).multiply(BigInteger.valueOf(1_000_000)))
                        val stamp = try { target.longValueExact() } catch (e: ArithmeticException) { throw NativeFormatException("Seek timestamp overflow") }
                        input.seekTo(stamp)
                    }
                    if (token != result.generation()) continue
                    val packet = input.nextPacket()
                    if (packet == null) {
                        result.end(token)
                        synchronized(lock) {
                            if (!seeks.hasPending() && !cancelled.get() && !released) { finished = true; handler.post { if (!released) callback?.onContinueLoadingRequested(this@NativeMediaPeriod) } }
                            while (!released && !cancelled.get() && !seeks.hasPending()) lock.wait()
                        }
                        continue
                    }
                    while (!cancelled.get() && token == result.generation() && !result.offer(token, packet)) result.awaitChange(token, 250)
                    if (token == result.generation() && !cancelled.get()) {
                        val pts = java.nio.ByteBuffer.wrap(packet).order(java.nio.ByteOrder.LITTLE_ENDIAN).getLong(4)
                        val time = BigInteger.valueOf(pts).multiply(BigInteger.valueOf(info.timeBaseNumerator.toLong()))
                            .multiply(BigInteger.valueOf(1_000_000)).divide(BigInteger.valueOf(info.timeBaseDenominator.toLong()))
                        synchronized(lock) { bufferedUs = maxOf(bufferedUs, time.longValueExact()) }
                    }
                }
            }
        }

        /** Exclusive DSD production on this same loader; renderer polling never performs I/O. */
        private fun loadOriginalDsd(source: PreparedDsdAudioInput) {
            activeBackend = source
            var live = false; var retirementFailed = false; var lastStream: DsdQueueStream? = null
            val observed = checkNotNull(occurrence).copy(trackId = "native-stream:0")
            try {
                val info = source.descriptor; val dsd = source.dsdDescriptor
                val byteFrames = Math.addExact(dsd.validBitsPerChannel, 7) / 8
                if (info.origin != "ORIGINAL_DSD" || info.sampleRate != dsd.bitRateHz / 8 || info.channels != dsd.positions.size ||
                    info.length !is NativeBackendLength.ExactKnown || info.totalFrames != byteFrames || !info.requiresActivation)
                    throw NativeFormatException("Original DSD scheduling descriptor mismatch")
                val result = DsdQueueStream(dsd, observed, backendRetirement, source as? dev.usbdac.media3.DsdReportSource) { requested -> synchronized(lock) {
                    if (released || cancelled.get() || resultOccurrenceMismatch(requested)) false
                    else { activationRequested = requested; lock.notifyAll(); true }
                } }.also { lastStream = it }
                synchronized(lock) { if (seeks.hasPending()) result.reset() }
                handler.post {
                    if (!released && !cancelled.get()) {
                        stream = result; tracks = TrackGroupArray(TrackGroup(result.trackFormat()))
                        onDuration(toMicros(dsd.validBitsPerChannel, 1, dsd.bitRateHz)); callback?.onPrepared(this@NativeMediaPeriod)
                    } else result.close()
                }
                while (!cancelled.get()) {
                    synchronized(lock) { while (!released && !cancelled.get() && !selected && !backendRetirement.hasRequest()) lock.wait() }
                    if (released || cancelled.get()) break
                    val retiring = backendRetirement.begin()
                    if (retiring != null) {
                        if (live) { try { source.retireDecoder(); live = false } catch (failure: Throwable) { retirementFailed = true; backendRetirementFailed = true; throw failure } }
                        backendRetirement.acknowledge(retiring)
                    }
                    if (backendRetirement.isRetired()) {
                        synchronized(lock) { while (!released && !cancelled.get() && !seeks.hasPending()) lock.wait() }
                        if (released || cancelled.get()) break
                        if (!backendRetirement.beginReprepare()) continue
                    }
                    if (backendRetirement.waitingAfterHandoff()) {
                        synchronized(lock) { while (!released && !cancelled.get() && backendRetirement.waitingAfterHandoff() && !seeks.hasPending()) lock.wait() }
                        if (released || cancelled.get()) break
                        val deadline = System.nanoTime() + 2_000_000_000L
                        synchronized(lock) {
                            while (!released && !cancelled.get() && backendRetirement.waitingAfterHandoff()) {
                                val remaining = deadline - System.nanoTime()
                                if (remaining <= 0) throw IOException("DSD reselection was not authorized")
                                lock.wait(minOf(250L, maxOf(1L, remaining / 1_000_000)))
                            }
                        }
                        if (released || cancelled.get()) break
                    }
                    if (!live && !backendRetirement.isRetired() && !backendRetirement.waitingAfterHandoff()) {
                        val authorization = synchronized(lock) {
                            while (!released && !cancelled.get() && !backendRetirement.hasRequest() && activationRequested != result.nativeOccurrence()) lock.wait()
                            activationRequested
                        }
                        if (released || cancelled.get()) break
                        if (backendRetirement.hasRequest() || authorization == null) continue
                        val reprepare = backendRetirement.needsReprepare()
                        if (reprepare) source.reprepare() else source.activate()
                        val current = synchronized(lock) { !released && !cancelled.get() && !backendRetirement.hasRequest() && activationRequested == authorization && result.nativeOccurrence() == authorization }
                        if (!current) { try { source.retireDecoder() } catch (failure: Throwable) { retirementFailed = true; backendRetirementFailed = true; throw failure }; continue }
                        live = true; if (reprepare) backendRetirement.activated()
                    }
                    val claim = seeks.claim(result); val token = claim.generation
                    var terminalSeek = false
                    claim.positionUs?.let { raw ->
                        val requested = BigInteger.valueOf(raw).multiply(BigInteger.valueOf(info.sampleRate.toLong())).add(BigInteger.valueOf(999999)).divide(BigInteger.valueOf(1_000_000)).longValueExact()
                        val target = requested.coerceAtMost(byteFrames)
                        val ack = source.seek(target, token)
                        NativeSeekClock.validate(token, target, info.length, info.seekMethod, ack)
                        synchronized(lock) {
                            if (!released && !cancelled.get() && !seeks.hasPending() && token == result.generation()) {
                                if (!result.seeked(token, ack.actualFrame)) throw NativeFormatException("DSD seek epoch changed")
                                bufferedUs = if (ack.atEnd) toMicros(dsd.validBitsPerChannel, 1, dsd.bitRateHz) else toMicros(ack.actualFrame, 1, info.sampleRate)
                                if (ack.atEnd) {
                                    result.end(token); result.maybeThrowError(); finished = true; terminalSeek = true
                                    handler.post { if (!released) callback?.onContinueLoadingRequested(this@NativeMediaPeriod) }
                                }
                            }
                        }
                    }
                    if (terminalSeek) {
                        synchronized(lock) { while (!released && !cancelled.get() && !seeks.hasPending() && !backendRetirement.hasRequest()) lock.wait() }
                        continue
                    }
                    if (token != result.generation() || cancelled.get() || released) continue
                    val block = source.nextDsdBlock()
                    if (block == null) {
                        synchronized(lock) {
                            if (!seeks.hasPending() && !cancelled.get() && !released && token == result.generation()) {
                                result.end(token); result.maybeThrowError(); finished = true
                                handler.post { if (!released) callback?.onContinueLoadingRequested(this@NativeMediaPeriod) }
                            }
                            while (!released && !cancelled.get() && !seeks.hasPending() && !backendRetirement.hasRequest()) lock.wait()
                        }
                        continue
                    }
                    while (!cancelled.get() && token == result.generation() && !backendRetirement.hasRequest() && !result.offer(token, block)) result.awaitChange(token, 250)
                    if (token == result.generation() && !cancelled.get()) synchronized(lock) {
                        bufferedUs = maxOf(bufferedUs, toMicros(block.firstSourceBit, 1, dsd.bitRateHz))
                    }
                }
            } finally {
                activeBackend = null
                try { source.close(); if (!retirementFailed) backendRetirement.acknowledgeFinalClose(lastStream?.lastOccurrence() ?: observed) }
                catch (failure: Throwable) { backendRetirementFailed = true; throw failure }
            }
        }

        private fun loadNormalized(source: PreparedNativeAudioInput) {
            activeBackend = source
            var decoderLive = false
            var retirementFailed = false
            val observed = checkNotNull(occurrence).copy(trackId = "native-stream:0")
            var lastStream: NormalizedPcmSampleStream? = null
            var publishedDsdKey: dev.usbdac.media3.DsdOccurrenceKey? = null
            fun event(state: String, detail: String, current: dev.usbdac.media3.NativePcmOccurrence = observed) {
                if (observation?.offerSource(current, state, detail) == false) observation.fail("Native backend event queue full")
            }
            try {
                val info = source.descriptor
                val dynamic = source as? DeferredNativeAudioInput
                if (info.deferredFormat != (dynamic != null)) throw NativeFormatException("Deferred source contract mismatch")
                var dynamicEndUs = 0L
                val result = NormalizedPcmSampleStream(info, observed, backendRetirement, source as? dev.usbdac.media3.DsdReportSource,
                    source as? dev.usbdac.media3.DsdConversionEvidenceSource) { requested -> synchronized(lock) {
                    if (released || cancelled.get() || resultOccurrenceMismatch(requested)) false
                    else { activationRequested = requested; lock.notifyAll(); true }
                } }.also { lastStream = it }
                synchronized(lock) { if (seeks.hasPending()) result.reset() }
                decoderLive = !info.requiresActivation
                if (decoderLive) event("decoder_requested", "${info.backendId} native context")
                handler.post {
                    if (!released && !cancelled.get()) {
                        backendDescriptor = info; stream = result; tracks = TrackGroupArray(TrackGroup(result.trackFormat()))
                        val duration = when (val length = info.length) { is NativeBackendLength.ExactKnown -> toMicros(length.frames, 1, info.sampleRate); is NativeBackendLength.RenderBounded -> C.TIME_UNSET }
                        onDuration(duration); publishDescriptor(result)
                        callback?.onPrepared(this@NativeMediaPeriod)
                    } else result.close()
                }
                while (!cancelled.get()) {
                    synchronized(lock) {
                        while (!released && !cancelled.get() && !selected && !backendRetirement.hasRequest()) lock.wait()
                    }
                    if (released || cancelled.get()) break
                    val retiringOccurrence = backendRetirement.begin()
                    if (retiringOccurrence != null) {
                        if (decoderLive) {
                            try { source.retireDecoder(); decoderLive = false }
                            catch (failure: Throwable) { retirementFailed = true; backendRetirementFailed = true; throw failure }
                            event("decoder_retired", "${info.backendId} native context closed", retiringOccurrence)
                        }
                        backendRetirement.acknowledge(retiringOccurrence)
                    }
                    if (info.requiresActivation && !decoderLive && !backendRetirement.isRetired() && !backendRetirement.waitingAfterHandoff() && !backendRetirement.needsReprepare()) {
                        val authorization = synchronized(lock) {
                            while (!released && !cancelled.get() && !backendRetirement.hasRequest() && activationRequested != result.nativeOccurrence()) lock.wait()
                            activationRequested
                        }
                        if (released || cancelled.get()) break
                        if (backendRetirement.hasRequest() || authorization == null) continue
                        source.activate()
                        val current = synchronized(lock) { !released && !cancelled.get() && !backendRetirement.hasRequest() && activationRequested == authorization && result.nativeOccurrence() == authorization }
                        if (!current) {
                            try { source.retireDecoder() } catch (failure: Throwable) { retirementFailed = true; backendRetirementFailed = true; throw failure }
                            event("stale_activation_retired", "${info.backendId} stale engine closed", authorization); continue
                        }
                        decoderLive = true; event("decoder_requested", "${info.backendId} engine activated ${source.activationEvidence().orEmpty().take(128)}", authorization)
                    }
                    if (backendRetirement.isRetired()) {
                        synchronized(lock) {
                            while (!released && !cancelled.get() && !seeks.hasPending()) lock.wait()
                        }
                        if (released || cancelled.get()) break
                        if (!backendRetirement.beginReprepare()) continue
                    }
                    if (backendRetirement.waitingAfterHandoff()) {
                        synchronized(lock) {
                            while (!released && !cancelled.get() && backendRetirement.waitingAfterHandoff() && !seeks.hasPending()) lock.wait()
                        }
                        if (released || cancelled.get()) break
                        val deadline = System.nanoTime() + 2_000_000_000L
                        synchronized(lock) {
                            while (!released && !cancelled.get() && backendRetirement.waitingAfterHandoff()) {
                                val remaining = deadline - System.nanoTime()
                                if (remaining <= 0) throw IOException("Native backend reselection was not authorized")
                                lock.wait(minOf(250L, maxOf(1L, remaining / 1_000_000)))
                            }
                        }
                        if (released || cancelled.get()) break
                    }
                    if (backendRetirement.needsReprepare()) {
                        synchronized(lock) { if (!seeks.hasPending()) seeks.request(0, null) }
                        val authorization = if (info.requiresActivation) synchronized(lock) {
                            while (!released && !cancelled.get() && activationRequested != result.nativeOccurrence()) lock.wait()
                            activationRequested
                        } else result.nativeOccurrence()
                        if (released || cancelled.get()) break
                        source.reprepare()
                        val current = synchronized(lock) { !released && !cancelled.get() && (!info.requiresActivation || (authorization != null && activationRequested == authorization && result.nativeOccurrence() == authorization)) }
                        if (!current) {
                            try { source.retireDecoder() } catch (failure: Throwable) { retirementFailed = true; backendRetirementFailed = true; throw failure }
                            event("stale_activation_retired", "${info.backendId} stale reprepare closed", authorization ?: observed); continue
                        }
                        decoderLive = true; event("decoder_requested", "${info.backendId} retained-owner reprepare", authorization ?: observed)
                        backendRetirement.activated()
                    }
                    val claim = seeks.claim(result); val token = claim.generation
                    val targetUs = claim.positionUs
                    if (targetUs != null) {
                        if (dynamic != null) {
                            val acknowledged = dynamic.seekDynamic(targetUs, token)
                            val committed = synchronized(lock) {
                                if (released || cancelled.get() || seeks.hasPending() || token != result.generation()) false
                                else if (!result.commitDynamicSeek(token, targetUs, acknowledged, claim.intentFence)) false
                                else {
                                    dynamicEndUs = acknowledged.positionUs
                                    if (!acknowledged.atEnd && acknowledged.positionUs != targetUs) discontinuity = token to acknowledged.positionUs
                                    true
                                }
                            }
                            if (!committed) continue
                            if (acknowledged.atEnd) handler.post {
                                if (synchronized(lock) { !released && !cancelled.get() && !seeks.hasPending() && token == result.generation() }) onDuration(acknowledged.positionUs)
                            }
                        } else {
                        val target = BigInteger.valueOf(targetUs).multiply(BigInteger.valueOf(info.sampleRate.toLong()))
                            .add(BigInteger.valueOf(999999)).divide(BigInteger.valueOf(1_000_000))
                        val requested = try { target.longValueExact() } catch (_: ArithmeticException) { throw NativeFormatException("Normalized seek overflow") }
                        val frame = when (val length = info.length) {
                            is NativeBackendLength.ExactKnown -> requested.coerceAtMost(length.frames)
                            is NativeBackendLength.RenderBounded -> {
                                if (requested > length.maxFrames && observedEndFrame?.let { requested >= it } != true) throw NativeFormatException("seek_unavailable")
                                requested
                            }
                        }
                        val acknowledged = source.seek(frame, token)
                        NativeSeekClock.validate(token, frame, info.length, info.seekMethod, acknowledged)
                        val committed = synchronized(lock) {
                            if (released || cancelled.get() || seeks.hasPending() || token != result.generation()) false
                            else if (!result.commitSeek(token, targetUs, requested, acknowledged, claim.intentFence)) false
                            else {
                                bufferedEndFrame = acknowledged.actualFrame
                                if (!acknowledged.atEnd) NativeSeekClock.discontinuityUs(requested, acknowledged, info.sampleRate, targetUs)?.let { discontinuity = token to it }
                                true
                            }
                        }
                        if (!committed) continue
                        if (acknowledged.atEnd && info.length is NativeBackendLength.RenderBounded) handler.post {
                            if (synchronized(lock) { !released && !cancelled.get() && !seeks.hasPending() && token == result.generation() })
                                onDuration(toMicros(acknowledged.actualFrame, 1, info.sampleRate))
                        }
                        }
                    }
                    if (token != result.generation()) continue
                    var dsdKeyForBlock: dev.usbdac.media3.DsdOccurrenceKey? = null
                    if (info.origin == "DSD_CONVERTED_PCM") {
                        val deadline = System.nanoTime() + 2_000_000_000L
                        var report = result.bindConversion(token)
                        while (report == null && !released && !cancelled.get() && token == result.generation() && !seeks.hasPending()) {
                            if (System.nanoTime() >= deadline) throw NativeFormatException("DSD source occurrence not admitted")
                            result.awaitChange(token, 100); report = result.bindConversion(token)
                        }
                        if (released || cancelled.get() || token != result.generation() || seeks.hasPending()) continue
                        val metadata = checkNotNull(report)
                        dsdKeyForBlock = metadata.key
                        if (publishedDsdKey != metadata.key) {
                            if (observation?.offerSource(metadata.key.occurrence, "dsd_source", "rate=${metadata.bitRateHz} validBits=${metadata.validBitsPerChannel} epoch=${metadata.key.sourceEpoch} plan=${metadata.key.planRevision}") == false)
                                observation.fail("DSD source observation unavailable")
                            publishedDsdKey = metadata.key
                        }
                    }
                    var dynamicBlock: NativeDynamicPcmBlock? = null
                    val block = try {
                        if (dynamic != null) dynamic.nextDynamic().also { dynamicBlock = it }?.block else source.next()
                    } catch (error: NativeBackendFailure) {
                        if (!error.preserveVerifiedPrefix || cancelled.get() || released || token != result.generation()) throw error
                        result.failAfterVerifiedPrefix(token, error)
                        handler.post { if (!released) callback?.onContinueLoadingRequested(this@NativeMediaPeriod) }
                        return
                    }
                    if (block != null && result.nativeTerminalPosition()?.seek?.let { it.identity.seekGeneration == token && it.atEnd } == true)
                        throw NativeFormatException("Terminal native seek emitted PCM")
                    if (block == null) {
                        val endFrame = synchronized(lock) {
                            if (released || cancelled.get() || seeks.hasPending() || token != result.generation()) null
                            else if (dynamic != null) dynamicEndUs.takeIf { result.finishDynamic(token, it) }
                            else bufferedEndFrame.takeIf { result.finish(token, it) }
                        } ?: continue
                        if (info.length is NativeBackendLength.RenderBounded) {
                            if (dynamic == null) observedEndFrame = endFrame
                            handler.post {
                            if (synchronized(lock) { !released && !cancelled.get() && !seeks.hasPending() && token == result.generation() })
                                onDuration(if (dynamic != null) endFrame else toMicros(endFrame, 1, info.sampleRate))
                            }
                        }
                        synchronized(lock) {
                            if (!seeks.hasPending() && !cancelled.get() && !released) { finished = true; handler.post { if (!released) callback?.onContinueLoadingRequested(this@NativeMediaPeriod) } }
                            while (!released && !cancelled.get() && !seeks.hasPending() && !backendRetirement.hasRequest()) lock.wait()
                        }
                        continue
                    }
                    var offered = false
                    while (!cancelled.get() && token == result.generation() && !backendRetirement.hasRequest()) {
                        if (if (dynamicBlock != null) result.offerDynamic(token, checkNotNull(dynamicBlock)) else result.offer(token, block)) { offered = true; break }
                        result.awaitChange(token, 250)
                    }
                    if (!offered) block.dsdConversionSpan?.let { identity ->
                        val key = dev.usbdac.media3.DsdConversionSpanKey(dsdKeyForBlock ?: throw NativeFormatException("DSD block source not bound"), identity)
                        val conversion = source as? dev.usbdac.media3.DsdConversionEvidenceSource ?: throw NativeFormatException("DSD conversion source unavailable")
                        conversion.discarded(key, block.sourceFrameStart, block.frameCount)
                        if (!conversion.retireDsdConversionSpan(key)) throw NativeFormatException("DSD unqueued span retirement unresolved")
                    }
                    if (offered && token == result.generation() && !cancelled.get()) synchronized(lock) {
                        if (dynamicBlock != null) {
                            dynamicEndUs = checkNotNull(dynamicBlock).endTimeUs
                            bufferedUs = maxOf(bufferedUs, checkNotNull(dynamicBlock).presentationTimeUs)
                        } else {
                            bufferedEndFrame = Math.addExact(block.sourceFrameStart, block.frameCount.toLong())
                            bufferedUs = maxOf(bufferedUs, toMicros(block.sourceFrameStart, 1, info.sampleRate))
                        }
                    }
                }
            } finally {
                activeBackend = null
                try {
                    source.close()
                    val last = lastStream?.lastAdmittedOccurrence() ?: lastStream?.lastOccurrence() ?: observed
                    if (decoderLive) event("decoder_retired", "${source.descriptor.backendId} native context closed", last)
                    if (!retirementFailed) backendRetirement.acknowledgeFinalClose(last)
                }
                catch (failure: Throwable) { backendRetirementFailed = true; event("decoder_retirement_failed", "native context retirement failed"); throw failure }
            }
        }
    }

    private var bufferedEndFrame = 0L
    private fun resultOccurrenceMismatch(expected: dev.usbdac.media3.NativePcmOccurrence): Boolean = stream?.nativeOccurrence() != expected

    private fun toMicros(value: Long, numerator: Int, denominator: Int): Long = try {
        BigInteger.valueOf(value).multiply(BigInteger.valueOf(numerator.toLong())).multiply(BigInteger.valueOf(1_000_000))
            .divide(BigInteger.valueOf(denominator.toLong())).longValueExact()
    } catch (_: ArithmeticException) { throw NativeFormatException("Native duration overflow") }
}
