package dev.usbdac.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.util.Clock
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.BaseRenderer
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.MediaClock
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.RendererConfiguration
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.exoplayer.source.SinglePeriodTimeline
import dev.usbdac.StreamRequest
import dev.usbdac.media3.*
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

@OptIn(UnstableApi::class)
class ShortFiniteCapacityStartTest {
    private class TestSink : ForwardingAudioSink(UsbDacAudioSink(object : OutputSource {
        override fun open(request: StreamRequest): OpenedOutput = error("unexpected physical output")
        override fun close(output: OpenedOutput) = Unit
        override fun takeLookAgain() = false
        override fun setVolumeMultiplier(multiplier: Float) = Unit
    })) {
        lateinit var capturedListener: AudioSink.Listener
        var pending = false;var drains = 0
        override fun setListener(listener: AudioSink.Listener) { this.capturedListener=listener }
        override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
            buffer.position(buffer.limit()); return true
        }
        override fun hasPendingData() = pending
        override fun playToEndOfStream() { drains++ }
        override fun isEnded() = true
        override fun play() = Unit
        override fun pause() = Unit
        override fun flush() = Unit
        override fun reset() = Unit
        fun opened() = capturedListener.onAudioTrackInitialized(config())
        fun released() = capturedListener.onAudioTrackReleased(config())
        private fun config() = AudioSink.AudioTrackConfig(C.ENCODING_PCM_32BIT,32000,12,false,false,4096)
    }
    private class TestRenderer(private val sink: AudioSink) : BaseRenderer(C.TRACK_TYPE_AUDIO), MediaClock,
        NativeTerminalClockSource, NativeFiniteStartSource {
        var terminal: NativeTerminalClockPosition? = null
        var proof: NativeFiniteStartProof? = null
        var ended = false; var enables = 0
        override fun getName() = "finite-control"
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
        override fun onPositionReset(positionUs: Long, joining: Boolean, sampleStreamIsResetToKeyFrame: Boolean) = Unit
        override fun onStarted() = sink.play()
        override fun onStopped() = sink.pause()
        override fun onDisabled() = sink.reset()
        override fun onReset() = sink.reset()
        override fun render(positionUs: Long, elapsedRealtimeUs: Long) = Unit
        override fun isReady() = true
        override fun isEnded() = ended
        override fun getPositionUs() = 0L
        override fun setPlaybackParameters(playbackParameters: PlaybackParameters) = Unit
        override fun getPlaybackParameters() = PlaybackParameters.DEFAULT
        override fun hasSkippedSilenceSinceLastCall() = false
        override fun nativeTerminalPosition() = terminal
        override fun nativeFiniteStartProof() = proof
        override fun nativeRequiresPresentationRetention() = proof != null
    }
    private class TestStream(var position: NativeTerminalPosition) : SampleStream, NativeTerminalPositionStream, NativeBackendRetirementStream {
        var retirementPending = false
        var valid = true
        override fun nativeTerminalPosition() = position.takeIf { valid }
        override fun nativeOccurrence() = position.identity.takeIf { valid }
        override fun markBackendOccurrenceAdmitted(expected: NativePcmOccurrence) = expected == position.identity
        override fun requestBackendRetirement(expected: NativePcmOccurrence) = expected == position.identity
        override fun backendRetired(expected: NativePcmOccurrence) = false
        override fun backendRetirementPending(expected: NativePcmOccurrence) = retirementPending
        override fun claimBackendHandoff(expected: NativePcmOccurrence) = NativeBackendHandoff.CLAIMED
        override fun authorizeBackendReselection(expected: NativePcmOccurrence) = expected == position.identity
        override fun activateBackend(expected: NativePcmOccurrence) = expected == position.identity
        override fun cancelPendingBackendRetirement(expected: NativePcmOccurrence) = false
        override fun isReady() = true
        override fun maybeThrowError() = Unit
        override fun readData(holder: FormatHolder, buffer: DecoderInputBuffer, readFlags: Int) = C.RESULT_NOTHING_READ
        override fun skipData(positionUs: Long) = 0
    }
    private fun verifyFiniteStartAndHandoff(sameNative: Boolean, staleOnly: Boolean = false) {
        val timeline=SinglePeriodTimeline(100000,true,false,false,null,MediaItem.EMPTY)
        val uid=timeline.getUidOfPeriod(0)
        val outerA=MediaSource.MediaPeriodId(uid,10); val outerB=MediaSource.MediaPeriodId(uid,11); val outerC=MediaSource.MediaPeriodId(uid,12)
        fun occurrence(token:String,seq:Long)=NativePcmOccurrence("test",token,"queue-$token",MediaSource.MediaPeriodId("local-$token",seq),"audio",0,0)
        val a=occurrence("a",10);val b=occurrence("b",11);val c=occurrence("c",12)
        val end=NativeFiniteEndpoint(3200,32000,NativeEndpointAuthority.EXACT_SOURCE_LENGTH,a)
        val terminal=NativeTerminalPosition(a,end,null,true)
        val scope=Any();var revision=1L;var validOrder=true;var mutate=false;var reads=0;var waiting=true
        val evidence=object : NativePreparationEvidenceSource {
            override fun bindPreparationOwner(occurrence: NativePcmOccurrence, outerPeriodId: MediaSource.MediaPeriodId) = Unit
            override fun preparationSnapshot(): NativePreparationSnapshot {
                if(mutate && ++reads % 2 == 0) revision++
                return NativePreparationSnapshot(scope,revision,2,
                    listOf(NativePreparationOwner(a.copy(trackId=null),outerA,1),NativePreparationOwner(b.copy(trackId=null),outerB,if(validOrder)2 else 4)),
                    if(waiting)NativePreparationOwner(c.copy(trackId=null),outerC,3) else null)
            }
        }
        val lease=SinkLease();val rawNative=TestSink();val rawStock=TestSink()
        val nativeSink=LeaseAudioSink(rawNative,lease);val stockSink=LeaseAudioSink(rawStock,lease)
        val native=TestRenderer(nativeSink);val stock=TestRenderer(stockSink)
        val tracker=NativeTerminalPositionTracker();val gate=NativeDrainStartGate()
        val router=AudioRendererRouter(stock,native,stockSink,nativeSink,lease,{it.sampleMimeType=="audio/x-native"},tracker,gate,evidence){true}
        val nativeFormat=Format.Builder().setSampleMimeType("audio/x-native").build()
        val stockFormat=Format.Builder().setSampleMimeType("audio/raw").build()
        router.init(0,PlayerId.UNSET,Clock.DEFAULT)
        val oldStream=TestStream(terminal)
        router.enable(RendererConfiguration.DEFAULT,arrayOf(nativeFormat),oldStream,0,false,false,0,0,outerA)
        tracker.select(outerA);rawNative.opened()
        val buffer=ByteBuffer.allocate(3200*8)
        nativeSink.beginNativeInterval(NativePcmIntervalBlock(a,0,3200,3200,0,32000,NativePcmNumericKind.SIGNED_MSB_INT32,true),buffer)
        assertTrue(nativeSink.handleBuffer(buffer,0,1))
        nativeSink.finishNativeIntervalBlock(buffer)
        nativeSink.playToEndOfStream();assertEquals(0,rawNative.drains);assertFalse(nativeSink.isEnded)
        native.terminal=NativeTerminalClockPosition(terminal,0)
        native.proof=NativeFiniteStartProof(a,end,0,3200)
        router.render(0,0)
        val base=DefaultLoadControl();val load=NativeDrainStartLoadControl(base,gate);load.onPrepared(PlayerId.UNSET)
        fun params(intent:Boolean=true,id:MediaSource.MediaPeriodId=outerA,speed:Float=1f,position:Long=0)=
            LoadControl.Parameters(PlayerId.UNSET,timeline,id,position,100000,speed,intent,false,C.TIME_UNSET,C.TIME_UNSET)
        assertFalse(base.shouldStartPlayback(params()));assertTrue(load.shouldStartPlayback(params()))
        assertFalse(load.shouldStartPlayback(params(false)))
        assertFalse(load.shouldStartPlayback(params(id=outerB)))
        assertFalse(load.shouldStartPlayback(params(speed=2f)))
        assertFalse(load.shouldStartPlayback(params(position=100000)))
        tracker.select(null);assertFalse(load.shouldStartPlayback(params()));tracker.select(outerA)
        waiting=false;assertFalse(load.shouldStartPlayback(params()));waiting=true
        validOrder=false;assertFalse(load.shouldStartPlayback(params()));validOrder=true
        oldStream.retirementPending=true;assertFalse(load.shouldStartPlayback(params()));oldStream.retirementPending=false
        oldStream.valid=false;assertFalse(load.shouldStartPlayback(params()));oldStream.valid=true
        val changed=a.copy(seekGeneration=1)
        oldStream.position=NativeTerminalPosition(changed,end.copy(identity=changed),null,true)
        assertFalse(load.shouldStartPlayback(params()));oldStream.position=terminal
        mutate=true;reads=0;assertFalse(load.shouldStartPlayback(params()));mutate=false
        val intent=tracker.invalidate()
        val noOp=checkNotNull(tracker.prepareIntent(intent,0));tracker.arm(noOp)
        assertFalse(load.shouldStartPlayback(params()))
        assertEquals(NativeSeekIntentOutcome.NO_SOURCE_RESET,tracker.disarm(intent))
        router.render(0,0)
        assertTrue("a proven no-op may re-establish fresh evidence",load.shouldStartPlayback(params()))
        if(staleOnly) {
            nativeSink.flush();assertFalse("a flushed output generation invalidates delivery proof",load.shouldStartPlayback(params()))
            router.resetPosition(0,true);assertFalse("a seek invalidates cached proof",load.shouldStartPlayback(params()))
            tracker.invalidate();assertFalse("a changed intent fence cannot reuse proof",load.shouldStartPlayback(params()))
            router.disable();rawNative.released();router.reset();load.onReleased(PlayerId.UNSET)
            return
        }
        router.replaceStream(arrayOf(if(sameNative)nativeFormat else stockFormat),TestStream(terminal),100000,100000,outerB)
        native.ended=true
        router.render(0,0)
        assertEquals("accepted but never-started predecessor must retain output",0,stock.enables)
        assertEquals(1,native.enables)
        assertTrue(load.shouldStartPlayback(params()))
        router.start();nativeSink.pause();nativeSink.playToEndOfStream();assertEquals(0,rawNative.drains)
        nativeSink.play();nativeSink.playToEndOfStream();assertEquals(1,rawNative.drains)
        rawNative.pending=true;router.render(0,0);assertEquals(0,stock.enables)
        rawNative.pending=false;router.render(100000,0);assertEquals(0,stock.enables)
        rawNative.released();router.render(100000,0)
        assertEquals(if(sameNative)0 else 1,stock.enables)
        assertEquals(if(sameNative)2 else 1,native.enables)
        router.stop();router.disable();router.reset();load.onReleased(PlayerId.UNSET)
    }
    @Test fun finiteCapacityStartsBeforeCrossModeHandoff() = verifyFiniteStartAndHandoff(false)
    @Test fun finiteCapacityStartsBeforeSameNativeHandoff() = verifyFiniteStartAndHandoff(true)
    @Test fun seekAndOutputReplacementInvalidateTheCapturedProof() = verifyFiniteStartAndHandoff(false,true)
    @Test fun acceptedOutputRequiresItsOwnStartBeforeNaturalRetirement() {
        val lease=SinkLease();val token=checkNotNull(lease.acquire())
        lease.trackOpened(token);val opened=checkNotNull(lease.outputSnapshot(token))
        lease.sinkConsumed(token,64);assertFalse(lease.mayRetireNaturally(token))
        lease.trackReleased(token)
        assertFalse("releasing an unstarted track is not presentation",lease.mayRetireNaturally(token))
        lease.trackOpened(token);assertNotEquals(opened.revision,checkNotNull(lease.outputSnapshot(token)).revision)
        lease.playRequested(token);assertTrue(lease.mayRetireNaturally(token))
        lease.flushed(token);assertEquals(0L,checkNotNull(lease.outputSnapshot(token)).sinkConsumedBytes)
        lease.beginRetirement(token);assertNull(lease.outputSnapshot(token))
        lease.trackReleased(token);lease.sinkResetCompleted(token);assertTrue(lease.isRetired(token))
    }
    @Test fun suppliedOutputIdentityIsASeparateLiveLeaseWitness() {
        val lease=SinkLease();val token=checkNotNull(lease.acquire());val first=Any()
        lease.observeNativeOutput(token,first);lease.sinkConsumed(token,64)
        val observed=checkNotNull(lease.outputSnapshot(token))
        assertSame(first,observed.nativeIdentity);assertEquals(1,observed.liveTracks);assertFalse(observed.started)
        assertFalse(lease.mayRetireNaturally(token))
        lease.playRequested(token);assertTrue(checkNotNull(lease.outputSnapshot(token)).started)
        val second=Any();lease.observeNativeOutput(token,second)
        assertNotEquals(observed.revision,checkNotNull(lease.outputSnapshot(token)).revision)
        lease.beginRetirement(token);lease.sinkResetCompleted(token);assertTrue(lease.isRetired(token))
    }
}
