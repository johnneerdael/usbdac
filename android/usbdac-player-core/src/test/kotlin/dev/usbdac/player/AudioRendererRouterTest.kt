package dev.usbdac.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.util.Clock
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.BaseRenderer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.MediaClock
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.RendererConfiguration
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.LoadControl
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.source.SinglePeriodTimeline
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SampleStream
import dev.usbdac.StreamRequest
import dev.usbdac.PcmOutput
import dev.usbdac.WriteFormat
import dev.usbdac.BitPerfectState
import java.nio.ByteBuffer
import kotlinx.coroutines.flow.MutableStateFlow
import dev.usbdac.media3.OpenedOutput
import dev.usbdac.media3.OutputSource
import dev.usbdac.media3.UsbDacAudioSink
import org.junit.Assert.*
import org.junit.Test

@OptIn(UnstableApi::class)
class AudioRendererRouterTest {
    @Test fun pinnedStockLoadingThresholdCanBlockAReadyShortPredecessor() {
        val baseline = DefaultLoadControl(); baseline.onPrepared(PlayerId.UNSET)
        val timeline = SinglePeriodTimeline(2_000_000, true, false, false, null, MediaItem.EMPTY)
        val period = MediaSource.MediaPeriodId(timeline.getUidOfPeriod(0), 1)
        fun parameters(bufferedUs: Long, requested: Boolean) = LoadControl.Parameters(PlayerId.UNSET, timeline,
            period, 0, bufferedUs, 1f, requested, false, C.TIME_UNSET, C.TIME_UNSET)
        assertEquals(1000, DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_MS)
        assertEquals(1000, DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_FOR_LOCAL_PLAYBACK_MS)
        for (playRequested in listOf(false, true)) {
            val short = parameters(85333, playRequested)
            assertTrue(baseline.shouldContinueLoading(short))
            assertFalse(baseline.shouldStartPlayback(short))
            assertTrue(baseline.shouldContinueLoading(short) || false) // independent of a parked period's isLoading=false
            assertTrue(baseline.shouldStartPlayback(parameters(1_100_000, playRequested)))
        }
        baseline.onReleased(PlayerId.UNSET)
    }
    private class Sink : ForwardingAudioSink(UsbDacAudioSink(object : OutputSource {
        override fun open(request: StreamRequest): OpenedOutput = error("unexpected output open")
        override fun close(output: OpenedOutput) = Unit
        override fun takeLookAgain() = false
        override fun setVolumeMultiplier(multiplier: Float) = Unit
    })) {
        lateinit var capturedListener: AudioSink.Listener
        override fun setListener(listener: AudioSink.Listener) { this.capturedListener = listener }
        override fun reset() = Unit
        fun opened() = capturedListener.onAudioTrackInitialized(config())
        fun released() = capturedListener.onAudioTrackReleased(config())
        private fun config() = AudioSink.AudioTrackConfig(C.ENCODING_PCM_16BIT, 48000, 12, false, false, 4096)
    }
    private class Fake(private val sink: AudioSink) : BaseRenderer(C.TRACK_TYPE_AUDIO), MediaClock, dev.usbdac.media3.NativeTerminalClockSource, dev.usbdac.media3.NativeDrainHandoffSource {
        var ended = false; var enables = 0; var resets = 0; var clockPosition = 0L
        var terminal: dev.usbdac.media3.NativeTerminalClockPosition? = null
        var handoff: dev.usbdac.media3.NativeDrainHandoff? = null
        override fun nativeTerminalPosition() = terminal
        override fun nativeDrainHandoff() = handoff
        override fun getName() = "fake"
        override fun supportsFormat(format: Format) = RendererCapabilities.create(C.FORMAT_HANDLED)
        override fun getMediaClock(): MediaClock = this
        override fun onEnabled(joining: Boolean, mayRenderStartOfStream: Boolean) {
            enables++
            sink.setListener(object : AudioSink.Listener {
                override fun onPositionDiscontinuity() = Unit
                override fun onUnderrun(bufferSize: Int, bufferSizeMs: Long, elapsedSinceLastFeedMs: Long) = Unit
                override fun onSkipSilenceEnabledChanged(skipSilenceEnabled: Boolean) = Unit
            })
        }
        override fun onPositionReset(positionUs: Long, joining: Boolean, sampleStreamIsResetToKeyFrame: Boolean) { clockPosition = positionUs; resets++ }
        override fun onStarted() = sink.play()
        override fun onStopped() = sink.pause()
        override fun onDisabled() = sink.reset()
        override fun onReset() = sink.reset()
        override fun render(positionUs: Long, elapsedRealtimeUs: Long) = Unit
        override fun isReady() = true
        override fun isEnded() = ended
        override fun getPositionUs() = clockPosition
        override fun setPlaybackParameters(playbackParameters: PlaybackParameters) = Unit
        override fun getPlaybackParameters() = PlaybackParameters.DEFAULT
        override fun hasSkippedSilenceSinceLastCall() = false
    }
    private fun stream() = object : SampleStream {
        override fun isReady() = true
        override fun maybeThrowError() = Unit
        override fun readData(holder: FormatHolder, buffer: DecoderInputBuffer, readFlags: Int) = C.RESULT_NOTHING_READ
        override fun skipData(positionUs: Long) = 0
    }
    private inner class Fixture {
        val lease = SinkLease(); val stockDelegate = Sink(); val nativeDelegate = Sink()
        val stockSink = LeaseAudioSink(stockDelegate, lease); val nativeSink = LeaseAudioSink(nativeDelegate, lease)
        val stock = Fake(stockSink); val native = Fake(nativeSink)
        val router = AudioRendererRouter(stock, native, stockSink, nativeSink, lease, { it.sampleMimeType == "audio/x-native" }) { true }
        val pcm = Format.Builder().setSampleMimeType("audio/raw").build()
        val nativeFormat = Format.Builder().setSampleMimeType("audio/x-native").build()
        val oldStream = stream(); val nextStream = stream(); val id = MediaSource.MediaPeriodId("period")
        init {
            router.init(0, PlayerId.UNSET, Clock.DEFAULT)
            router.enable(RendererConfiguration.DEFAULT, arrayOf(pcm), oldStream, 0, false, false, 0, 0, id)
            router.start(); stockDelegate.opened()
        }
        fun replace() = router.replaceStream(arrayOf(nativeFormat), nextStream, 500000, 500000, id)
    }
    @Test fun crossModeHandoverWaitsForRealTrackRelease() {
        val f = Fixture(); assertSame(f.router, f.router.mediaClock)
        f.replace(); assertSame(f.nextStream, f.router.stream); assertFalse(f.router.hasReadStreamToEnd())
        f.stock.ended = true; f.router.render(500000, 0)
        assertEquals(0, f.native.enables)
        f.stockDelegate.released(); f.router.render(500000, 0)
        assertEquals(1, f.native.enables); assertSame(f.nextStream, f.router.stream)
    }
    @Test fun naturalTransitionUsesNewStreamStartRatherThanOldClock() {
        val f = Fixture(); f.stock.clockPosition = 600000; f.replace(); f.stock.ended = true
        f.router.render(600000, 0); f.stockDelegate.released(); f.router.render(600000, 0)
        assertEquals(1, f.native.enables); assertEquals(500000L, f.native.clockPosition)
        assertEquals(600000L, f.router.positionUs)
    }
    @Test fun sameNativeReplacementDoesNotApplyOldPeriodEndpointToNewBinding() {
        val lease = SinkLease(); val stockSink = LeaseAudioSink(Sink(), lease); val nativeSink = LeaseAudioSink(Sink(), lease)
        val stock = Fake(stockSink); val native = Fake(nativeSink); val tracker = NativeTerminalPositionTracker()
        val router = AudioRendererRouter(stock, native, stockSink, nativeSink, lease, { true }, tracker) { true }
        val id = MediaSource.MediaPeriodId("period", 1)
        fun state(token: String): dev.usbdac.media3.NativeTerminalPosition {
            val occurrence = dev.usbdac.media3.NativePcmOccurrence("run", token, token, id, "audio", 0, 0)
            val endpoint = dev.usbdac.media3.NativeFiniteEndpoint(4800, 48000, dev.usbdac.media3.NativeEndpointAuthority.EXACT_SOURCE_LENGTH, occurrence)
            return dev.usbdac.media3.NativeTerminalPosition(occurrence, endpoint, null, true)
        }
        fun source(value: dev.usbdac.media3.NativeTerminalPosition) = object : SampleStream, dev.usbdac.media3.NativeTerminalPositionStream {
            override fun nativeTerminalPosition() = value
            override fun isReady() = true
            override fun maybeThrowError() = Unit
            override fun readData(holder: FormatHolder, buffer: DecoderInputBuffer, readFlags: Int) = C.RESULT_NOTHING_READ
            override fun skipData(positionUs: Long) = 0
        }
        val old = state("old"); val next = state("new"); val format = Format.Builder().setSampleMimeType("audio/x-native").build()
        router.init(0, PlayerId.UNSET, Clock.DEFAULT)
        router.enable(RendererConfiguration.DEFAULT, arrayOf(format), source(old), 0, false, false, 0, 0, id)
        native.terminal = dev.usbdac.media3.NativeTerminalClockPosition(old.copy(presentationEnded = true), 0)
        native.clockPosition = 200000
        router.replaceStream(arrayOf(format), source(next), 200000, 200000, MediaSource.MediaPeriodId("period", 2))
        assertEquals(200000L, router.positionUs)
    }
    @Test fun pendingSeekAbortsOldOutputAndAppliesTargetAfterRetirement() {
        val f = Fixture(); f.replace(); f.router.resetPosition(600000, true)
        assertEquals(0, f.native.enables)
        f.stockDelegate.released(); f.router.render(600000, 0)
        assertEquals(1, f.native.enables); assertEquals(600000L, f.native.clockPosition)
    }
    @Test fun seekBackDisablesPendingBindingBeforeOldItemReenabled() {
        val f = Fixture(); f.replace(); f.router.stop(); f.router.disable()
        f.stockDelegate.released()
        val oldAgain = stream()
        f.router.enable(RendererConfiguration.DEFAULT, arrayOf(f.pcm), oldAgain, 100000, false, false, 0, 0, f.id)
        f.router.start(); f.router.render(100000, 0)
        assertEquals(0, f.native.enables); assertEquals(2, f.stock.enables); assertSame(oldAgain, f.router.stream)
    }
    @Test fun startupOverrideRequiresTheLiveOldLeaseAndPresentedPeriod() {
        var written = 0L; var played = 0L; var opens = 0; var drainOnPlay = false
        val target = object : OutputSource {
            override fun open(request: StreamRequest): OpenedOutput {
                opens++
                val output = object : PcmOutput {
                    override val writableBytes get() = 32768
                    override fun write(buffer: ByteBuffer): Int { val n = buffer.remaining(); buffer.position(buffer.limit()); written += n / 8; return n }
                    override fun play() { if (drainOnPlay) played = written }; override fun pause() = Unit
                    override fun flush() = Unit; override fun drain() = Unit
                    override val isDrained get() = played == written
                    override val playedFrames get() = played
                    override val latencyFrames get() = written - played
                    override val bitPerfect = MutableStateFlow<BitPerfectState>(BitPerfectState.Unverifiable("test"))
                    override fun close() = Unit
                }
                return OpenedOutput(output, WriteFormat(request.sampleRate, request.channels, 4, 32, request.sampleRate, request.encoding), request)
            }
            override fun close(output: OpenedOutput) = output.output.close()
            override fun takeLookAgain() = false
            override fun setVolumeMultiplier(multiplier: Float) = Unit
        }
        val timeline = SinglePeriodTimeline(85333, true, false, false, null, MediaItem.EMPTY)
        val oldId = MediaSource.MediaPeriodId(timeline.getUidOfPeriod(0), 11)
        val nextId = MediaSource.MediaPeriodId("next", 12)
        val oldOccurrence = dev.usbdac.media3.NativePcmOccurrence("run", "old", "queue-old", oldId, "audio", 0, 0)
        val nextOccurrence = dev.usbdac.media3.NativePcmOccurrence("run", "next", "queue-next", nextId, "audio", 0, 0)
        val endpoint = dev.usbdac.media3.NativeFiniteEndpoint(4096, 48000, dev.usbdac.media3.NativeEndpointAuthority.EXACT_SOURCE_LENGTH, oldOccurrence)
        val oldPosition = dev.usbdac.media3.NativeTerminalPosition(oldOccurrence, endpoint, null, true)
        val nextPosition = dev.usbdac.media3.NativeTerminalPosition(nextOccurrence, null, null, false)
        fun terminalStream(value: dev.usbdac.media3.NativeTerminalPosition) = object : SampleStream, dev.usbdac.media3.NativeTerminalPositionStream {
            override fun nativeTerminalPosition() = value
            override fun isReady() = true; override fun maybeThrowError() = Unit
            override fun readData(holder: FormatHolder, buffer: DecoderInputBuffer, readFlags: Int) = C.RESULT_NOTHING_READ
            override fun skipData(positionUs: Long) = 0
        }
        val lease = SinkLease(); val stockSink = LeaseAudioSink(Sink(), lease)
        val sink = LeaseAudioSink(PolicyAudioSink(UsbDacAudioSink(target), false, null) {}, lease)
        val native = Fake(sink); val tracker = NativeTerminalPositionTracker(); val gate = NativeDrainStartGate()
        val router = AudioRendererRouter(Fake(stockSink), native, stockSink, sink, lease, { true }, tracker, gate) { true }
        val format = Format.Builder().setSampleMimeType("audio/x-native").build()
        router.init(0, PlayerId.UNSET, Clock.DEFAULT)
        router.enable(RendererConfiguration.DEFAULT, arrayOf(format), terminalStream(oldPosition), 0, false, false, 0, 0, oldId)
        val pcm = Format.Builder().setSampleMimeType("audio/raw").setSampleRate(48000).setChannelCount(2).setPcmEncoding(C.ENCODING_PCM_32BIT).build()
        sink.configure(AudioSink.AudioSinkConfig.Builder(pcm).setTimeline(timeline).setMediaPeriodId(oldId).build())
        assertTrue(sink.handleBuffer(ByteBuffer.allocateDirect(4096 * 8), 0, 1)); assertEquals(4096L, written)
        native.terminal = dev.usbdac.media3.NativeTerminalClockPosition(oldPosition, 0)
        router.replaceStream(arrayOf(format), terminalStream(nextPosition), 85333, 85333, nextId)
        native.handoff = dev.usbdac.media3.NativeDrainHandoff(oldOccurrence, nextOccurrence, 48000)
        val baseline = DefaultLoadControl(); val load = NativeDrainStartLoadControl(baseline, gate); load.onPrepared(PlayerId.UNSET)
        fun parameters(id: MediaSource.MediaPeriodId = oldId, speed: Float = 1f) = LoadControl.Parameters(PlayerId.UNSET, timeline, id, 0, 85333, speed, false, false, C.TIME_UNSET, C.TIME_UNSET)
        load.onTracksSelected(parameters(), androidx.media3.exoplayer.source.TrackGroupArray.EMPTY, emptyArray())
        val wrappedAllocator = load.getAllocator(PlayerId.UNSET)
        val baselineAllocator = baseline.getAllocator(PlayerId.UNSET)
        assertEquals(baselineAllocator.individualAllocationLength, wrappedAllocator.individualAllocationLength)
        val beforeAllocation = baselineAllocator.totalBytesAllocated
        val allocation = wrappedAllocator.allocate()
        assertEquals(beforeAllocation + wrappedAllocator.individualAllocationLength, baselineAllocator.totalBytesAllocated)
        wrappedAllocator.release(allocation)
        assertEquals(beforeAllocation, baselineAllocator.totalBytesAllocated)
        assertEquals(baseline.getBackBufferDurationUs(PlayerId.UNSET), load.getBackBufferDurationUs(PlayerId.UNSET))
        assertEquals(baseline.retainBackBufferFromKeyframe(PlayerId.UNSET), load.retainBackBufferFromKeyframe(PlayerId.UNSET))
        assertTrue(router.isReady); assertFalse(router.isEnded); assertTrue(baseline.shouldContinueLoading(parameters()))
        assertEquals(baseline.shouldContinueLoading(parameters()), load.shouldContinueLoading(parameters()))
        val full = LoadControl.Parameters(PlayerId.UNSET, timeline, oldId, 0, 60_000_000, 1f, false, false, C.TIME_UNSET, C.TIME_UNSET)
        assertFalse(baseline.shouldContinueLoading(full)); assertFalse(load.shouldContinueLoading(full))
        assertTrue(baseline.shouldContinueLoading(parameters())); assertTrue(load.shouldContinueLoading(parameters()))
        assertEquals(baseline.shouldContinuePreloading(PlayerId.UNSET, timeline, oldId, 85333),
            load.shouldContinuePreloading(PlayerId.UNSET, timeline, oldId, 85333))
        assertFalse(baseline.shouldStartPlayback(parameters())); assertTrue(load.shouldStartPlayback(parameters()))
        assertFalse(load.shouldStartPlayback(parameters(oldId.copyWithWindowSequenceNumber(99))))
        assertFalse(load.shouldStartPlayback(parameters(MediaSource.MediaPeriodId(oldId.periodUid, 11, 0))))
        assertFalse(load.shouldStartPlayback(parameters(speed = 2f)))
        val other = NativeDrainStartLoadControl(DefaultLoadControl(), NativeDrainStartGate()); other.onPrepared(PlayerId.UNSET)
        assertFalse(other.shouldStartPlayback(parameters())); other.onStopped(PlayerId.UNSET)
        played = written; assertFalse(load.shouldStartPlayback(parameters())); played = 0
        native.handoff = null; assertFalse(load.shouldStartPlayback(parameters()))
        native.handoff = dev.usbdac.media3.NativeDrainHandoff(oldOccurrence, nextOccurrence, 48000)
        router.start(); assertFalse(load.shouldStartPlayback(parameters()))
        router.stop(); assertTrue(load.shouldStartPlayback(parameters()))
        tracker.invalidate(); assertFalse(load.shouldStartPlayback(parameters()))
        assertEquals(1, opens); assertEquals(0L, played)
        drainOnPlay = true; router.start(); assertEquals(4096L, played)
        router.stop(); router.disable(); router.reset(); load.onReleased(PlayerId.UNSET)
    }
    @Test fun saturatedRepeatUsesOnlyThePlayingOccurrencesActualUnpresentedInterval() {
        var written = 0L; var played = 0L
        val target = object : OutputSource {
            override fun open(request: StreamRequest): OpenedOutput {
                val output = object : PcmOutput {
                    override val writableBytes get() = ((4800L - (written - played)).coerceAtLeast(0) * 8).toInt()
                    override fun write(buffer: ByteBuffer): Int { val n = minOf(buffer.remaining(), writableBytes) / 8 * 8; buffer.position(buffer.position() + n); written += n / 8; return n }
                    override fun play() = Unit; override fun pause() = Unit; override fun flush() = Unit; override fun drain() = Unit
                    override val isDrained get() = played == written
                    override val playedFrames get() = played
                    override val latencyFrames get() = written - played
                    override val bitPerfect = MutableStateFlow<BitPerfectState>(BitPerfectState.Unverifiable("test"))
                    override fun close() = Unit
                }
                return OpenedOutput(output, WriteFormat(request.sampleRate, request.channels, 4, 32, request.sampleRate, request.encoding), request)
            }
            override fun close(output: OpenedOutput) = output.output.close()
            override fun takeLookAgain() = false
            override fun setVolumeMultiplier(multiplier: Float) = Unit
        }
        val timeline = SinglePeriodTimeline(85333, true, false, false, null, MediaItem.EMPTY)
        val uid = timeline.getUidOfPeriod(0)
        fun occurrence(token: String, sequence: Long) = dev.usbdac.media3.NativePcmOccurrence("run", token, "queue", MediaSource.MediaPeriodId("local", sequence), "audio", 0, 0)
        val a = occurrence("a", 8); val b = occurrence("b", 9); val c = occurrence("c", 10)
        val outerA = MediaSource.MediaPeriodId(uid, 8); val outerB = MediaSource.MediaPeriodId(uid, 9); val outerC = MediaSource.MediaPeriodId(uid, 10)
        val end = dev.usbdac.media3.NativeFiniteEndpoint(4096, 48000, dev.usbdac.media3.NativeEndpointAuthority.EXACT_SOURCE_LENGTH, a)
        val stateA = dev.usbdac.media3.NativeTerminalPosition(a, end, null, true)
        val stateB = dev.usbdac.media3.NativeTerminalPosition(b, end.copy(identity = b), null, false)
        fun source(value: dev.usbdac.media3.NativeTerminalPosition) = object : SampleStream, dev.usbdac.media3.NativeTerminalPositionStream {
            override fun nativeTerminalPosition() = value
            override fun isReady() = true; override fun maybeThrowError() = Unit
            override fun readData(holder: FormatHolder, buffer: DecoderInputBuffer, readFlags: Int) = C.RESULT_NOTHING_READ
            override fun skipData(positionUs: Long) = 0
        }
        val scope = Any(); var revision = 1L; var mapWaiting = true; var mutateOnSecondRead = false; var reads = 0
        val evidence = object : dev.usbdac.media3.NativePreparationEvidenceSource {
            override fun bindPreparationOwner(occurrence: dev.usbdac.media3.NativePcmOccurrence, outerPeriodId: MediaSource.MediaPeriodId) = Unit
            override fun preparationSnapshot(): dev.usbdac.media3.NativePreparationSnapshot {
                if (mutateOnSecondRead && ++reads % 2 == 0) revision++
                return dev.usbdac.media3.NativePreparationSnapshot(scope, revision, 2,
                    listOf(dev.usbdac.media3.NativePreparationOwner(a.copy(trackId = null), outerA), dev.usbdac.media3.NativePreparationOwner(b.copy(trackId = null), outerB)),
                    dev.usbdac.media3.NativePreparationOwner(c.copy(trackId = null), if (mapWaiting) outerC else null))
            }
        }
        val lease = SinkLease(); val stockSink = LeaseAudioSink(Sink(), lease)
        val sink = LeaseAudioSink(PolicyAudioSink(UsbDacAudioSink(target), false, null) {}, lease)
        val native = Fake(sink); val tracker = NativeTerminalPositionTracker(); val gate = NativeDrainStartGate()
        val router = AudioRendererRouter(Fake(stockSink), native, stockSink, sink, lease, { true }, tracker, gate, evidence) { true }
        val nativeFormat = Format.Builder().setSampleMimeType("audio/x-native").build()
        router.init(0, PlayerId.UNSET, Clock.DEFAULT)
        router.enable(RendererConfiguration.DEFAULT, arrayOf(nativeFormat), source(stateA), 0, false, false, 0, 0, outerA)
        val pcm = Format.Builder().setSampleMimeType("audio/raw").setSampleRate(48000).setChannelCount(2).setPcmEncoding(C.ENCODING_PCM_32BIT).build()
        sink.configure(AudioSink.AudioSinkConfig.Builder(pcm).setTimeline(timeline).setMediaPeriodId(outerA).build())
        val firstBuffer = ByteBuffer.allocateDirect(4096 * 8)
        sink.beginNativeInterval(dev.usbdac.media3.NativePcmIntervalBlock(a, 0, 4096, 4096, 0, 48000, dev.usbdac.media3.NativePcmNumericKind.SIGNED_MSB_INT32), firstBuffer)
        assertTrue(sink.handleBuffer(firstBuffer, 0, 1)); sink.finishNativeIntervalBlock(firstBuffer); sink.sealNativeInterval(a)
        native.terminal = dev.usbdac.media3.NativeTerminalClockPosition(stateA, 0)
        router.replaceStream(arrayOf(nativeFormat), source(stateB), 85333, 85333, outerB)
        native.terminal = dev.usbdac.media3.NativeTerminalClockPosition(stateB, 85333)
        router.render(0, 0)
        val secondBuffer = ByteBuffer.allocateDirect(4096 * 8)
        sink.beginNativeInterval(dev.usbdac.media3.NativePcmIntervalBlock(b, 0, 4096, 4096, 85333, 48000, dev.usbdac.media3.NativePcmNumericKind.SIGNED_MSB_INT32), secondBuffer)
        assertFalse(sink.handleBuffer(secondBuffer, 85333, 1)); assertEquals(4800L, written)
        val baseline = DefaultLoadControl(); val load = NativeDrainStartLoadControl(baseline, gate); load.onPrepared(PlayerId.UNSET)
        val params = LoadControl.Parameters(PlayerId.UNSET, timeline, outerA, 0, 170666, 1f, false, false, C.TIME_UNSET, C.TIME_UNSET)
        assertTrue(router.isReady); assertFalse(baseline.shouldStartPlayback(params)); assertTrue(load.shouldStartPlayback(params))
        val otherPlayer = PlayerId("other"); load.onPrepared(otherPlayer)
        val otherParams = LoadControl.Parameters(otherPlayer, timeline, outerA, 0, 170666, 1f, false, false, C.TIME_UNSET, C.TIME_UNSET)
        assertFalse(load.shouldStartPlayback(otherParams)); load.onReleased(otherPlayer)
        played = 4096; assertFalse(load.shouldStartPlayback(params)); played = 0
        mapWaiting = false; assertFalse(load.shouldStartPlayback(params)); mapWaiting = true
        mutateOnSecondRead = true; reads = 0; assertFalse(load.shouldStartPlayback(params)); mutateOnSecondRead = false
        sink.reset(); written = 0; played = 0
        sink.configure(AudioSink.AudioSinkConfig.Builder(pcm).setTimeline(timeline).setMediaPeriodId(outerA).build())
        assertTrue(sink.handleBuffer(ByteBuffer.allocateDirect(4096 * 8), 0, 1))
        assertFalse(load.shouldStartPlayback(params)) // a replacement output is not the captured lease interval
        router.resetPosition(0, true); assertFalse(load.shouldStartPlayback(params))
        router.disable(); router.reset(); load.onReleased(PlayerId.UNSET)
    }
    @Test fun digitalStockOnlyKeepsSingleOwnerUntilProviderRelease() {
        val lease = SinkLease(); val bridge = RouterDigitalLeaseBridge(lease); val delegate = Sink()
        val sink = LeaseAudioSink(delegate, lease, bridge); val stock = Fake(sink)
        val router = AudioRendererRouter(stock, null, sink, null, lease, { false }) { true }
        val pcm = Format.Builder().setSampleMimeType("audio/raw").build()
        router.init(0, PlayerId.UNSET, Clock.DEFAULT)
        router.enable(RendererConfiguration.DEFAULT, arrayOf(pcm), stream(), 0, false, false, 0, 0, MediaSource.MediaPeriodId("one"))
        router.start(); assertSame(router, router.mediaClock)
        assertEquals(DigitalOutputLeaseAttempt.ACQUIRED, bridge.acquire(1, 100)); delegate.opened()
        router.stop(); router.disable(); delegate.released()
        // Listener is diagnostic only in digital mode: the provider's real async release owns the count.
        assertFalse(bridge.isCurrent(1, 100)); assertNull(lease.acquire())
        bridge.beginRetirement(1, 100); bridge.onReleased(1, 100)
        assertNotNull(lease.acquire())
    }
}
