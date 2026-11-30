@file:Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")
package dev.usbdac.formats.archive

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.Clock
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.BaseRenderer
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.RendererConfiguration
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SinglePeriodTimeline
import dev.usbdac.BitPerfectState
import dev.usbdac.PcmOutput
import dev.usbdac.StreamRequest
import dev.usbdac.WriteFormat
import dev.usbdac.formats.essential.*
import dev.usbdac.media3.*
import dev.usbdac.player.*
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test

@OptIn(UnstableApi::class)
class ShortFiniteCapacityGateTest {
    @Test fun actualOrderedRootsAndRendererDoNotRetireAnUnstartedPredecessor() {
        val gate=OrderedPreparationGate()
        val timeline=SinglePeriodTimeline(100000,true,false,false,null,MediaItem.EMPTY)
        val uid=timeline.getUidOfPeriod(0)
        fun occurrence(token:String,sequence:Long)=NativePcmOccurrence("run",token,"queue-$token",MediaSource.MediaPeriodId("local-$token",sequence),"audio",0,0)
        val a=occurrence("a",10);val b=occurrence("b",11);val c=occurrence("c",12)
        val ta=gate.register(a.copy(trackId=null));val tb=gate.register(b.copy(trackId=null));val tc=gate.register(c.copy(trackId=null))
        assertTrue(ta.await { false });assertTrue(ta.beginOpen());ta.opened()
        assertTrue(tb.await { false });assertTrue(tb.beginOpen());tb.opened()
        val waiter=Thread { tc.await { false } }.apply { isDaemon=true;start() }
        val deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(2)
        while(gate.preparationSnapshot()?.waiting==null && System.nanoTime()<deadline)Thread.yield()
        val pressure=checkNotNull(gate.preparationSnapshot());assertNotNull(pressure.waiting)
        assertEquals(listOf(1L,2L),pressure.opened.map { it.registrationOrder });assertEquals(3L,pressure.waiting!!.registrationOrder)
        var accepted=0L;var presented=0L;var plays=0;var drains=0;var closes=0
        val target=object:OutputSource {
            override fun open(request:StreamRequest):OpenedOutput {
                val output=object:PcmOutput {
                    override val writableBytes get()=256000
                    override fun write(buffer:ByteBuffer):Int { val n=buffer.remaining()/8*8;buffer.position(buffer.position()+n);accepted+=n/8;return n }
                    override fun play(){plays++};override fun pause()=Unit;override fun flush()=Unit
                    override fun drain(){drains++}
                    override val isDrained get()=drains>0 && presented==accepted
                    override val playedFrames get()=presented
                    override val latencyFrames get()=accepted-presented
                    override val bitPerfect=MutableStateFlow<BitPerfectState>(BitPerfectState.Unverifiable("private test"))
                    override fun close(){closes++}
                }
                return OpenedOutput(output,WriteFormat(request.sampleRate,request.channels,4,32,request.sampleRate,request.encoding),request)
            }
            override fun close(output:OpenedOutput)=output.output.close()
            override fun takeLookAgain()=false
            override fun setVolumeMultiplier(multiplier:Float)=Unit
        }
        val descriptor=NativeBackendDescriptor("vgm-test","BRSTM","audio/x-vgmstream",32000,2,16,3200,
            NativePcmNumericKind.SIGNED_MSB_INT32,null,false,"rendered","trusted",0,listOf(1,2),
            origin="VGMSTREAM",sourcePrecisionBits=16)
        val retirement=BackendRetirementGate(Any()){}
        val source=NormalizedPcmSampleStream(descriptor,a,retirement)
        var frame=0
        while(frame<3200){val count=minOf(1024,3200-frame)
            assertTrue(source.offer(0,NativeNormalizedBlock(0,frame.toLong(),count,descriptor.numericKind,
                ByteArray(count*8),2,NativeSpanProof.RenderedEngineSpan(frame.toLong(),count))));frame+=count
        }
        source.end(0)
        val lease=SinkLease();val sink=LeaseAudioSink(PolicyAudioSink(UsbDacAudioSink(target),false,null){},lease)
        val native=NativeAudioRenderer(sink,{_,_,_->},null,{true})
        val stockSink=LeaseAudioSink(UsbDacAudioSink(target),lease)
        var stockEnabled=0
        val stock=object:BaseRenderer(C.TRACK_TYPE_AUDIO) {
            override fun getName()="stock-control"
            override fun supportsFormat(format:androidx.media3.common.Format)=RendererCapabilities.create(C.FORMAT_HANDLED)
            override fun onEnabled(joining:Boolean,mayRenderStartOfStream:Boolean){stockEnabled++}
            override fun render(positionUs:Long,elapsedRealtimeUs:Long)=Unit
            override fun isReady()=true
            override fun isEnded()=false
        }
        val tracker=NativeTerminalPositionTracker();val startup=NativeDrainStartGate()
        val router=AudioRendererRouter(stock,native,stockSink,sink,lease,{it.sampleMimeType==NormalizedPcmSampleStream.MIME},tracker,startup,gate){native.isDecoderRetired()}
        val outerA=MediaSource.MediaPeriodId(uid,10);val outerB=MediaSource.MediaPeriodId(uid,11)
        router.init(0,PlayerId.UNSET,Clock.DEFAULT)
        router.enable(RendererConfiguration.DEFAULT,arrayOf(source.trackFormat()),AdmittedSampleStream(source),0,false,false,0,0,outerA)
        tracker.select(outerA)
        repeat(80){router.render(0,0)}
        assertEquals(3200L,accepted);assertEquals(0L,presented);assertEquals(0,plays)
        val base=DefaultLoadControl();val control=NativeDrainStartLoadControl(base,startup);control.onPrepared(PlayerId.UNSET)
        fun parameters(intent:Boolean)=LoadControl.Parameters(PlayerId.UNSET,timeline,outerA,0,100000,1f,intent,false,C.TIME_UNSET,C.TIME_UNSET)
        assertFalse(base.shouldStartPlayback(parameters(true)));assertTrue(control.shouldStartPlayback(parameters(true)))
        assertFalse(control.shouldStartPlayback(parameters(false)))
        val stockFormat=androidx.media3.common.Format.Builder().setSampleMimeType("audio/raw").build()
        val dummy=object:androidx.media3.exoplayer.source.SampleStream {
            override fun isReady()=true;override fun maybeThrowError()=Unit
            override fun readData(holder:androidx.media3.exoplayer.FormatHolder,buffer:androidx.media3.decoder.DecoderInputBuffer,readFlags:Int)=C.RESULT_NOTHING_READ
            override fun skipData(positionUs:Long)=0
        }
        router.replaceStream(arrayOf(stockFormat),dummy,100000,100000,outerB)
        repeat(10){router.render(0,0)}
        assertEquals("unstarted predecessor must not be closed",0,closes);assertEquals(0,stockEnabled)
        assertTrue(control.shouldStartPlayback(parameters(true)))
        router.start();assertTrue(plays>0);presented=accepted
        repeat(80){router.render(100000,0);retirement.begin()?.let { retirement.acknowledge(it) }}
        assertTrue(drains>0);assertEquals(1,closes);assertEquals(1,stockEnabled)
        router.stop();router.disable();router.reset();ta.retired();waiter.join(2000);tc.cancel();tb.retired();control.onReleased(PlayerId.UNSET)
    }
}
