package dev.usbdac.formats.vgmstream

import android.net.Uri
import android.content.Intent
import android.os.SystemClock
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.usbdac.BitPerfectState
import dev.usbdac.PcmOutput
import dev.usbdac.StreamEncoding
import dev.usbdac.StreamRequest
import dev.usbdac.WriteFormat
import dev.usbdac.media3.NativePcmEvent
import dev.usbdac.media3.NativePcmNumericKind
import dev.usbdac.media3.NativePcmObservationChannel
import dev.usbdac.media3.NativePcmSpanKind
import dev.usbdac.media3.OpenedOutput
import dev.usbdac.media3.OutputSource
import dev.usbdac.player.OutputFactoryAudit
import dev.usbdac.player.SourceDecision
import dev.usbdac.player.SourceDecisionStatus
import dev.usbdac.player.UsbDacPlayback
import dev.usbdac.player.UsbDacPlayer
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Collections
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/**
 * First private configured-source queue. A supplied memory output is never
 * USB-selector evidence. Follow-on queue: BCSTM, BFSTM LE/BE, ADX 2/3,
 * stock-compatible WEM RIFF and independently qualified RIFX, duplicate
 * media IDs, pause/seek/back/repeat and cancellation/retirement edge cases.
 */
@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class VgmstreamConfiguredPlayerGoalProbe {
    private data class Control(val name: String, val key: String, val rate: Int, val channels: Int,
                               val samples: ShortArray, val bytes: ByteArray)
    private fun lane(frame: Int, channel: Int): Short =
        if (channel == 0) (100 + frame % 97).toShort() else (-200 - frame % 89).toShort()
    private fun littleSamples(samples: ShortArray, bits: Int): ByteArray {
        val out = ByteBuffer.allocate(samples.size * bits / 8).order(ByteOrder.LITTLE_ENDIAN)
        samples.forEach { if (bits == 16) out.putShort(it) else out.putInt(it.toInt() shl 16) }
        return out.array()
    }
    private fun brstm(): Control {
        val frames = 3200; val offset = 0x100
        val b = ByteBuffer.allocate(offset + frames * 4).order(ByteOrder.BIG_ENDIAN)
        b.put("RSTM".toByteArray()); b.putShort(4, 0xfeff.toShort()); b.putShort(6, 1); b.putInt(8, b.capacity()); b.putShort(12, 0x40)
        "HEAD".toByteArray().copyInto(b.array(),0x40)
        b.put(0x48,1); b.put(0x49,1); b.put(0x4a,2); b.putShort(0x4c,32000)
        b.putInt(0x50,400); b.putInt(0x54,frames); b.putInt(0x58,offset); b.putInt(0x60,frames*2); b.putInt(0x70,frames*2)
        val samples = ShortArray(frames*2)
        repeat(frames) { frame -> repeat(2) { ch -> val sample=lane(frame,ch);samples[frame*2+ch]=sample;b.putShort(offset+ch*frames*2+frame*2,sample) } }
        return Control("first.brstm","brstm-one",32000,2,samples,b.array())
    }
    private fun wave(): Control {
        val frames=4800;val samples=ShortArray(frames*2){i->lane(i/2,i%2)}
        val b=ByteBuffer.allocate(44+samples.size*2).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray());b.putInt(b.capacity()-8);b.put("WAVEfmt ".toByteArray());b.putInt(16)
        b.putShort(1);b.putShort(2);b.putInt(48000);b.putInt(192000);b.putShort(4);b.putShort(16);b.put("data".toByteArray());b.putInt(samples.size*2)
        samples.forEach { b.putShort(it) }
        return Control("middle.wav","stock-wave",48000,2,samples,b.array())
    }
    private fun fsb(): Control {
        val firstFrames=3200;val secondFrames=2205;val size0=firstFrames*2;val size1=secondFrames*2
        val b=ByteBuffer.allocate(0x90+size0+size1).order(ByteOrder.LITTLE_ENDIAN)
        "FSB2".toByteArray().copyInto(b.array());b.putInt(4,2);b.putInt(8,0x80);b.putInt(12,size0+size1)
        repeat(2){p->val h=0x10+p*0x40;val frames=if(p==0)firstFrames else secondFrames
            b.putShort(h,0x40);b.putInt(h+0x20,frames);b.putInt(h+0x24,frames*2);b.putInt(h+0x30,0x111)
            b.putInt(h+0x34,if(p==0)32000 else 22050);b.putShort(h+0x3e,1)}
        repeat(firstFrames){b.putShort(0x90+it*2,(700+it%53).toShort())}
        val samples=ShortArray(secondFrames){(-300-it%97).toShort()}
        samples.forEachIndexed { i,sample -> b.putShort(0x90+size0+i*2,sample) }
        return Control("last.fsb","fsb-two",22050,1,samples,b.array())
    }
    private class Record(val request: StreamRequest) {
        val bytes=ByteArrayOutputStream();@Volatile var closes=0;@Volatile var zeroWrites=0;@Volatile var partialWrites=0
        @Volatile var drainCalls=0;@Volatile var drainedAccepted=-1L;@Volatile var drainedPresented=-1L
        @Volatile var acceptedFrames=0L;@Volatile var presentedFrames=0L;@Volatile var lastWritable=0
        @Volatile var playing=true;@Volatile var drained=false
        var predecessorActuallyDrained=true
    }
    /** Paced in-probe target; it does not select, negotiate, or access USB. */
    private class SuppliedPcm(private val trace: (String) -> Unit) : OutputSource {
        val records=Collections.synchronizedList(mutableListOf<Record>())
        private var active=0;var maxActive=0
        override fun open(request: StreamRequest): OpenedOutput {
            check(request.encoding==StreamEncoding.PCM && request.bitDepth in setOf(16,32))
            val record=Record(request)
            synchronized(records){
                records.lastOrNull()?.let { previous ->
                    record.predecessorActuallyDrained=previous.closes==1 && previous.drainCalls>0 &&
                        previous.drainedAccepted>0 && previous.drainedAccepted==previous.drainedPresented
                }
                records.add(record);active++;maxActive=maxOf(maxActive,active)
            }
            trace("output_open request=$request")
            val format=WriteFormat(request.sampleRate,request.channels,request.bitDepth/8,request.bitDepth,request.sampleRate,request.encoding)
            val pcm=object : PcmOutput {
                private var written=0L;private var presented=0L;private var playing=true;private var tick=SystemClock.elapsedRealtimeNanos()
                private var first=true;private var partial=true;private var closed=false
                private fun update(){val now=SystemClock.elapsedRealtimeNanos();if(playing){val can=(now-tick)*format.counterRateHz/1_000_000_000L;val n=minOf(can,written-presented);presented+=n;tick=if(n==can)tick+n*1_000_000_000L/format.counterRateHz else now}else tick=now;record.presentedFrames=presented}
                override val writableBytes: Int get(){update();return ((format.counterRateHz/10-(written-presented)).coerceAtLeast(0)*format.bytesPerFrame).toInt().also{record.lastWritable=it}}
                override fun write(buffer: ByteBuffer): Int {
                    if(first){first=false;record.zeroWrites++;trace("output_zero rate=${request.sampleRate}");return 0}
                    val offered=buffer.remaining()/format.bytesPerFrame
                    val room=writableBytes/format.bytesPerFrame
                    val frames=minOf(offered,room,if(partial)7 else 512)
                    if(frames==0)return 0
                    if(frames<offered){record.partialWrites++;if(partial)trace("output_partial rate=${request.sampleRate} offered=$offered accepted=$frames");partial=false}
                    val copy=ByteArray(frames*format.bytesPerFrame);buffer.get(copy)
                    synchronized(records){record.bytes.write(copy)};written+=frames;record.acceptedFrames=written;return copy.size
                }
                override fun play(){update();playing=true;record.playing=true;tick=SystemClock.elapsedRealtimeNanos()}
                override fun pause(){update();playing=false;record.playing=false}
                override fun flush(){written=0;presented=0;record.acceptedFrames=0;record.presentedFrames=0;tick=SystemClock.elapsedRealtimeNanos()}
                override fun drain(){record.drainCalls++;trace("output_drain rate=${request.sampleRate} accepted=$written presented=$presented")}
                override val isDrained get()=run{
                    update()
                    val done=written==presented
                    record.drained=done
                    if(done && record.drainCalls>0){record.drainedAccepted=written;record.drainedPresented=presented}
                    done
                }
                override val playedFrames get()=run{update();presented}
                override val latencyFrames get()=run{update();written-presented}
                override val bitPerfect=MutableStateFlow<BitPerfectState>(BitPerfectState.Unverifiable("supplied software control"))
                override fun close(){synchronized(records){check(!closed);closed=true;record.closes++;active--};trace("output_close rate=${request.sampleRate} accepted=$written presented=$presented")}
            }
            return OpenedOutput(pcm,format,request)
        }
        override fun close(output: OpenedOutput)=output.output.close()
        override fun takeLookAgain()=false
        override fun setVolumeMultiplier(multiplier: Float)=Unit
    }
    private data class NativeCapture(val rate: Int,val channels: Int,val bytes: ByteArray)
    private fun runQueue(androidTrack: Boolean, only: String? = null) {
        val instrumentation=InstrumentationRegistry.getInstrumentation();val context=instrumentation.targetContext
        val controls=when(only){null->listOf(brstm(),wave(),fsb());"brstm"->listOf(brstm());"fsb"->listOf(fsb());else->error("unknown control")}
        val nativeCount=controls.count { it.name!="middle.wav" }
        val temp=File(context.cacheDir,"vgm-configured-${UUID.randomUUID()}")
        check(temp.mkdir())
        val files=controls.map { control -> File(temp,control.name).also { it.writeBytes(control.bytes) } }
        // The platform AudioTrack sink has no keyed-observation capability.
        val observation=if(androidTrack)null else NativePcmObservationChannel("vgm-${UUID.randomUUID()}")
        val running=AtomicBoolean(true);val events=Collections.synchronizedList(mutableListOf<NativePcmEvent>())
        val retired=CountDownLatch(controls.size);val retiredIds=mutableSetOf<String>()
        val native=Collections.synchronizedList(mutableListOf<NativeCapture>())
        val observerFailure=AtomicReference<Throwable?>()
        val history=ArrayDeque<String>()
        fun trace(value: String) { synchronized(history) {
            if(history.size==128)history.removeFirst()
            history.addLast("${SystemClock.elapsedRealtime()}:${value.take(384)}")
        } }
        val monitor=observation?.let { channel -> Thread {
            try {
                while(running.get() || !channel.isDrained()) {
                    val event=channel.awaitEvent(50) ?: continue
                    if(event is NativePcmEvent.Normalized){
                        val copy=ByteArray(event.pcm.remaining());event.pcm.duplicate().get(copy)
                        native.add(NativeCapture(event.key.sampleRate,event.key.channels,copy))
                        check(event.key.numericKind==NativePcmNumericKind.SIGNED_MSB_INT32 && event.key.spanKind==NativePcmSpanKind.RENDERED_ENGINE_SPAN)
                    }
                    if(event is NativePcmEvent.Source && event.state=="source_retired" && retiredIds.add(event.occurrence.occurrenceToken)) retired.countDown()
                    when(event) {
                        is NativePcmEvent.Source -> trace("source occurrence=${event.occurrence.occurrenceToken} state=${event.state} detail=${event.detail}")
                        is NativePcmEvent.Descriptor -> trace("descriptor occurrence=${event.occurrence.occurrenceToken} codec=${event.descriptor.codec} rate=${event.descriptor.sampleRate} channels=${event.descriptor.channels} backend=${event.descriptor.backendId}")
                        is NativePcmEvent.Eos -> trace("native_eos occurrence=${event.occurrence.occurrenceToken} frames=${event.emittedFrames}")
                        else -> Unit
                    }
                    events.add(event);channel.acknowledge(event)
                }
            } catch(t: Throwable) { observerFailure.set(t);channel.fail("goal observer failed") }
        }.apply { isDaemon=true;start() } }
        val decisions=Collections.synchronizedMap(mutableMapOf<String,SourceDecision>())
        val transitions=Collections.synchronizedList(mutableListOf<Int>())
        val reports=Collections.synchronizedList(mutableListOf<dev.usbdac.player.SignalPathReport>())
        val done=CountDownLatch(1);val error=AtomicReference<Throwable?>();val wasPlaying=AtomicBoolean(false)
        val terminalPosition=AtomicLong(-1);val terminalDuration=AtomicLong(-1)
        val player=AtomicReference<UsbDacPlayback?>();val output=if(androidTrack)null else SuppliedPcm(::trace)
        val activity=AtomicReference<VgmstreamFocusTestActivity?>()
        val playIntentLosses=Collections.synchronizedList(mutableListOf<String>())
        val outputAudit=AtomicReference<OutputFactoryAudit?>()
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.Default)
        var released=false;var rootsRetired=false
        try {
            val foreground=instrumentation.startActivitySync(Intent(instrumentation.context,VgmstreamFocusTestActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as VgmstreamFocusTestActivity
            activity.set(foreground)
            val focusDeadline=SystemClock.elapsedRealtime()+10_000
            while((!foreground.resumed || !foreground.focused) && SystemClock.elapsedRealtime()<focusDeadline) Thread.sleep(10)
            trace("foreground resumed=${foreground.resumed} focused=${foreground.focused} history=${foreground.focusTrace()}")
            assertTrue("foreground Activity did not resume and gain window focus: ${foreground.focusTrace()}",foreground.resumed && foreground.focused)
            instrumentation.runOnMainSync {
                try {
                    check(foreground.resumed && foreground.focused && foreground.hasWindowFocus()) { "foreground Activity lost focus before Player setup" }
                    val extension=VgmstreamFormats(observation=observation,selections=mapOf(
                        "brstm-one" to VgmstreamSelection(trustedStereoFlFr=true),"fsb-two" to VgmstreamSelection(program=2)))
                    val builder=UsbDacPlayer.Builder(context).setPlaybackExtension(extension)
                    if(output==null)builder.setAndroidPcmOutput() else {
                        val audit=OutputFactoryAudit.silentSuppliedPcm(UUID.randomUUID().toString(),output,extension,"vgmstream-configured-goal")
                        outputAudit.set(audit)
                        builder.setPcmOutputSource(output).setOutputFactoryAudit(audit)
                    }
                    val handle=builder.build();player.set(handle)
                    handle.addNativePresentationWitness { witness ->
                        trace("presentation currentSeq=${witness.currentPeriodId?.windowSequenceNumber} currentWindow=${witness.currentWindowIndex} readingSeq=${witness.readingPeriodId?.windowSequenceNumber} readingWindow=${witness.readingWindowIndex} position=${witness.positionMs} reason=${witness.reason} requested=${witness.playWhenReady} playing=${witness.isPlaying}")
                    }
                    scope.launch { handle.signalPath.collect { report ->
                        reports.add(report);report.lastSourceDecision?.let { decisions[it.mediaId]=it }
                        trace("signal mode=${report.outputMode} decoder=${report.decoderName} bits=${report.sourceValidBits} audioTrack=${report.audioTrackGeneration}/${report.audioTrackSampleRate}/${report.audioTrackEncoding} decision=${report.lastSourceDecision}")
                    } }
                    handle.player.addListener(object: Player.Listener {
                        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int){trace("transition item=${mediaItem?.mediaId} index=${handle.player.currentMediaItemIndex} reason=$reason");if(mediaItem!=null)transitions.add(handle.player.currentMediaItemIndex)}
                        override fun onIsPlayingChanged(isPlaying: Boolean){trace("isPlaying=$isPlaying");if(isPlaying)wasPlaying.set(true)}
                        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                            val state="playWhenReady=$playWhenReady reason=$reason resumed=${foreground.resumed} focused=${foreground.focused}"
                            trace(state);if(!playWhenReady && playIntentLosses.size<64)playIntentLosses.add(state)
                        }
                        override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) { trace("suppression=$playbackSuppressionReason") }
                        override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                            trace("position old=${oldPosition.mediaItemIndex}/${oldPosition.positionMs} new=${newPosition.mediaItemIndex}/${newPosition.positionMs} reason=$reason")
                        }
                        override fun onPlaybackStateChanged(playbackState: Int){trace("state=$playbackState index=${handle.player.currentMediaItemIndex} position=${handle.player.currentPosition} buffered=${handle.player.bufferedPosition}");if(playbackState==Player.STATE_ENDED){
                            terminalPosition.set(handle.player.currentPosition);terminalDuration.set(handle.player.duration);done.countDown()
                        }}
                        override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
                            val audio=tracks.groups.flatMap { group -> (0 until group.length).map { i ->
                                val f=group.getTrackFormat(i);"${f.sampleMimeType}/${f.sampleRate}/${f.channelCount}/${f.pcmEncoding}:selected=${group.isTrackSelected(i)}"
                            } }.take(12)
                            trace("tracks=$audio")
                        }
                        override fun onPlayerError(exception: PlaybackException){trace("playerError=${exception.errorCodeName} ${exception.message}");error.set(exception);done.countDown()}
                    })
                    val items=controls.mapIndexed { i,c -> MediaItem.Builder().setUri(Uri.fromFile(files[i]))
                        .setMediaId(c.name).setCustomCacheKey(c.key).build() }
                    if(androidTrack) handle.player.volume=0f
                    handle.player.setMediaItems(items);handle.player.prepare();trace("action=play resumed=${foreground.resumed} focused=${foreground.focused}");handle.player.play()
                } catch(t: Throwable){error.set(t);done.countDown()}
            }
            assertTrue("configured queue did not reach a terminal state",done.await(45,TimeUnit.SECONDS))
            error.get()?.let { throw AssertionError("configured Player failed",it) }
            val losses=synchronized(playIntentLosses){playIntentLosses.toList()}
            Log.i("VgmConfiguredGoal", "foreground mode=${if(androidTrack)"android_audio_track" else "supplied_pcm"} only=$only focus=${foreground.focusTrace()} playIntentLosses=$losses")
            instrumentation.runOnMainSync { player.get()?.release();released=true }
            error.get()?.let { throw AssertionError("configured Player failed during retirement",it) }
            if(!androidTrack) {
                assertTrue("native source roots did not retire",retired.await(5,TimeUnit.SECONDS))
                rootsRetired=true
                val liveMonitor=checkNotNull(monitor)
                running.set(false);liveMonitor.join(5000)
                assertFalse("observer did not retire",liveMonitor.isAlive);assertNull(observerFailure.get());assertNull(checkNotNull(observation).failure())
            }
            assertEquals(controls.indices.toList(),transitions.toList())
            assertEquals(100L,terminalDuration.get());assertEquals(100L,terminalPosition.get())
            controls.forEach { control -> assertEquals(if(control.name=="middle.wav")SourceDecisionStatus.STOCK else SourceDecisionStatus.NATIVE_CANDIDATE,decisions[control.name]?.status) }
            if(androidTrack) {
                assertTrue(wasPlaying.get())
                val snapshots=synchronized(reports){reports.toList()}
                assertTrue(snapshots.any { it.outputMode=="ANDROID" && it.audioTrackGeneration>0 && it.audioTrackSampleRate!=null })
                assertTrue(snapshots.filter { it.outputMode=="ANDROID" }.mapNotNull { it.audioTrackSampleRate }.containsAll(controls.map { it.rate }))
                assertTrue(snapshots.any { it.decoderName=="vgmstream-5bc6ae5-clear-s16-v1" && it.sourceValidBits==16 })
                Log.i("VgmConfiguredGoal", "mode=android_audio_track result=pass rates=${controls.map { it.rate }} terminalMs=${terminalPosition.get()} rootCloseReceipt=unavailable files=retained")
            } else {
                val descriptors=events.filterIsInstance<NativePcmEvent.Descriptor>().map { it.descriptor }
                fun settings(value: String)=MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
                    .joinToString(""){ "%02x".format(it.toInt() and 255) }
                if(controls.any { it.name=="first.brstm" }) assertTrue(descriptors.any { it.backendId=="vgmstream-5bc6ae5-clear-s16-v1" && it.codec=="BRSTM" && it.sampleRate==32000 && it.sourcePrecisionBits==16 })
                if(controls.any { it.name=="last.fsb" }) assertTrue(descriptors.any { it.backendId=="vgmstream-5bc6ae5-clear-s16-v1" && it.codec=="FSB" && it.sampleRate==22050 && it.channels==1 &&
                    it.settingsIdentity==settings("v1:2:2:stereo=false:one-pass") })
                val sourceEvents=events.filterIsInstance<NativePcmEvent.Source>()
                assertTrue(sourceEvents.count { it.state=="decoder_retired" && it.detail.contains("vgmstream") } >= nativeCount)
                assertTrue(sourceEvents.count { it.state=="source_retired" } >= controls.size)
                val nativeOccurrences=events.filterIsInstance<NativePcmEvent.Descriptor>()
                    .filter { it.descriptor.backendId=="vgmstream-5bc6ae5-clear-s16-v1" }.map { it.occurrence.occurrenceToken }.toSet()
                assertTrue(nativeOccurrences.size >= nativeCount && sourceEvents.filter { it.state=="source_retired" }
                    .map { it.occurrence.occurrenceToken }.toSet().containsAll(nativeOccurrences))
                for(control in controls.filter { it.name != "middle.wav" }) {
                    val actual=native.filter { it.rate==control.rate && it.channels==control.channels }.flatMap { it.bytes.asList() }.toByteArray()
                    assertArrayEquals(littleSamples(control.samples,32),actual)
                }
                val guard=outputAudit.get()!!.snapshot()
                assertTrue(guard.compositionVerified);assertEquals(0,guard.forbiddenAttempts);assertTrue(guard.suppliedPcmFactories>0)
                val records=synchronized(output!!.records){output.records.toList()};assertEquals(controls.size,records.size);assertEquals(1,output.maxActive)
                assertEquals(controls.map { it.rate },records.map { it.request.sampleRate })
                for((index,record) in records.withIndex()) {
                    val control=controls[index]
                    assertEquals(control.channels,record.request.channels)
                    assertTrue("successor opened only after predecessor drained and closed",record.predecessorActuallyDrained)
                    if(control.name=="middle.wav") assertEquals("Stock WAV producer format",16,record.request.bitDepth) else assertEquals(32,record.request.bitDepth)
                    assertArrayEquals(littleSamples(control.samples,record.request.bitDepth),record.bytes.toByteArray())
                    assertEquals(1,record.closes);assertTrue(record.zeroWrites>0);assertTrue(record.partialWrites>0)
                    assertTrue(record.drainCalls>0)
                    assertEquals((control.samples.size/control.channels).toLong(),record.drainedAccepted)
                    assertEquals(record.drainedAccepted,record.drainedPresented)
                }
                Log.i("VgmConfiguredGoal", "mode=supplied_pcm result=pass rates=${records.map { it.request.sampleRate }} bits=${records.map { it.request.bitDepth }} frames=${records.map { it.drainedAccepted }} terminalMs=${terminalPosition.get()} forbiddenFactories=${guard.forbiddenAttempts}")
            }
        } catch(failure: Throwable) {
            val snapshot=AtomicReference("main-looper-unresponsive")
            val captured=CountDownLatch(1)
            Handler(Looper.getMainLooper()).post {
                try {
                    val handle=player.get();val p=handle?.player
                    snapshot.set(if(p==null) "player-not-created" else "state=${p.playbackState} index=${p.currentMediaItemIndex} " +
                        "item=${p.currentMediaItem?.mediaId} position=${p.currentPosition} buffered=${p.bufferedPosition} duration=${p.duration} " +
                        "playing=${p.isPlaying} playWhenReady=${p.playWhenReady} suppression=${p.playbackSuppressionReason} " +
                        "error=${p.playerError} signal=${handle.signalPath.value} resumed=${activity.get()?.resumed} focused=${activity.get()?.focused}")
                } catch(t: Throwable) { snapshot.set("snapshot-error=${Log.getStackTraceString(t).take(4096)}") }
                finally { captured.countDown() }
            }
            try { captured.await(2,TimeUnit.SECONDS) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
            val outputState=if(output==null) "android_audio_track" else synchronized(output.records) {
                output.records.map { "${it.request}:bytes=${it.bytes.size()}:accepted=${it.acceptedFrames}:presented=${it.presentedFrames}:writable=${it.lastWritable}:playing=${it.playing}:drained=${it.drained}:zero=${it.zeroWrites}:partial=${it.partialWrites}:drain=${it.drainCalls}:closed=${it.closes}" }.toList().toString()
            }
            val traceSnapshot=synchronized(history){history.toList().takeLast(64)}
            val decisionSnapshot=synchronized(decisions){decisions.toMap()}
            val focusSnapshot=activity.get()?.focusTrace().orEmpty()
            val lossSnapshot=synchronized(playIntentLosses){playIntentLosses.toList()}
            val sourceSnapshot=synchronized(events) { events.filterIsInstance<NativePcmEvent.Source>().takeLast(24)
                .map { "${it.occurrence.occurrenceToken}:${it.state}:${it.detail.take(160)}" } }
            val descriptorSnapshot=synchronized(events) { events.filterIsInstance<NativePcmEvent.Descriptor>().takeLast(8)
                .map { "${it.occurrence.occurrenceToken}:${it.descriptor.backendId}:${it.descriptor.codec}:${it.descriptor.sampleRate}/${it.descriptor.channels}" } }
            Log.e("VgmConfiguredGoal", "failure mode=${if(androidTrack)"android_audio_track" else "supplied_pcm"} only=$only snapshot=${snapshot.get()} output=$outputState observer=${observation?.failure()} decisions=$decisionSnapshot",failure)
            Log.e("VgmConfiguredGoal", "nativeDescriptors=$descriptorSnapshot normalizedBlocks=${native.size}")
            Log.e("VgmConfiguredGoal", "foreground=$focusSnapshot playIntentLosses=$lossSnapshot")
            sourceSnapshot.forEachIndexed { i,line -> Log.e("VgmConfiguredGoal", "source[$i]=$line") }
            traceSnapshot.forEachIndexed { i,line -> Log.e("VgmConfiguredGoal", "trace[$i]=$line") }
            throw failure
        } finally {
            if(!released) instrumentation.runOnMainSync {
                try { player.get()?.release();released=true }
                catch(t: Throwable) { Log.e("VgmConfiguredGoal", "Player release failed; Activity remains alive",t) }
            }
            if(released) instrumentation.runOnMainSync { activity.get()?.finish() }
            scope.cancel();running.set(false);monitor?.join(5000)
            val outputsRetired=output==null || synchronized(output.records){output.records.all { it.closes==1 }}
            if(released && rootsRetired && outputsRetired && monitor?.isAlive==false) { observation?.close();files.forEach { check(it.delete()) };check(temp.delete()) }
        }
    }
    @Test fun suppliedPcmQueue()=runQueue(false)
    @Test fun androidAudioTrackQueue()=runQueue(true)
    @Test fun suppliedPcmBrstmOnly()=runQueue(false,"brstm")
    @Test fun androidAudioTrackBrstmOnly()=runQueue(true,"brstm")
    @Test fun suppliedPcmFsbProgramTwoOnly()=runQueue(false,"fsb")
    @Test fun androidAudioTrackFsbProgramTwoOnly()=runQueue(true,"fsb")
    @Test fun contentDispatchKeepsStockWaveSeparate() {
        val backend=VgmstreamBackend(emptyMap())
        listOf("RSTM","CSTM","FSTM","FSB1","FSB2").forEach { assertTrue(backend.recognizes(it.toByteArray())) }
        val adx=ByteArray(20).also { it[0]=0x80.toByte();it[4]=3;it[5]=0x12;it[6]=4 }
        assertTrue(backend.recognizes(adx))
        assertTrue(backend.recognizes(byteArrayOf(0xc8.toByte(),0xc3.toByte(),0xc1.toByte(),0x80.toByte())))
        assertFalse(backend.recognizes("RIFF0000WAVE".toByteArray()))
        assertFalse(backend.recognizes("RIFX0000WAVE".toByteArray()))
        adx[5]=0;assertFalse(backend.recognizes(adx))
    }
}
