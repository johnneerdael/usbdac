package dev.usbdac.player.iec

import android.media.AudioAttributes
import android.media.AudioFormat
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.PlaybackException
import dev.usbdac.player.*
import dev.usbdac.player.digital.*
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicReference

/** Configured stock-extractor path, synthetic output only; no receiver or device evidence. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class IecConfiguredPlayerTest {
    private val instrumentation get()=InstrumentationRegistry.getInstrumentation()
    private val playerError=AtomicReference<PlaybackException?>()
    @Volatile private var phase="setup"
    @Volatile private var focusState: () -> String = { "activity=not-started" }
    private fun waitFor(predicate: () -> Boolean) {
        val end=SystemClock.elapsedRealtime()+10_000
        while(SystemClock.elapsedRealtime()<end) {
            if(predicate()) return
            playerError.get()?.let { throw AssertionError("Player failed during $phase (${focusState()}): ${it.errorCodeName}",it) }
            Thread.sleep(10)
        }
        playerError.get()?.let { throw AssertionError("Player failed during $phase (${focusState()}): ${it.errorCodeName}",it) }
        fail("Timed out waiting for configured IEC player evidence during $phase (${focusState()})")
    }

    @Test fun testAc3ConfiguredPlayerPartialWriteAndSeek() = runConfiguredPlayer(IecCodec.AC3)
    @Test fun testEac3ConfiguredPlayerPartialWriteAndSeek() = runConfiguredPlayer(IecCodec.EAC3_BASE)
    @Test fun testAc3ConfiguredPlayerDrain() = runConfiguredPlayer(IecCodec.AC3,drainOnly=true)

    private fun runConfiguredPlayer(codec: IecCodec,drainOnly: Boolean=false) {
        val context=instrumentation.targetContext
        val isAc3=codec==IecCodec.AC3
        val au=instrumentation.context.assets.open(if(isAc3) "ac3-first-au.bin" else "eac3-first-au.bin").use { it.readBytes() }
        val input=context.cacheDir.resolve(if(drainOnly) "iec-configured-player.ac3" else "iec-configured-player.mp4")
        input.outputStream().use { stream ->
            if(drainOnly) repeat(8) { stream.write(au) }
            else instrumentation.context.assets.open(if(isAc3) "seek-ac3.mp4" else "seek-eac3.mp4").use { it.copyTo(stream) }
        }
        val uri=Uri.fromFile(input)
        val hash=MessageDigest.getInstance("SHA-256").digest(uri.toString().toByteArray()).joinToString("") { "%02x".format(it.toInt() and 255) }
        val attrs=AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
        val carrier=IecCarrier(AudioFormat.ENCODING_IEC61937,if(isAc3) 48000 else 192000,AudioFormat.CHANNEL_OUT_STEREO)
        val now=SystemClock.elapsedRealtime()
        val request=IecRequest(IecPurpose.VIRTUAL_ONLY,"configured-player","virtual-plan",codec,carrier,
            platformAttributes(attrs),null,null,1,"test-content","test-action",now+60_000,4L*1024*1024,128,
            contentUriSha256=hash,virtualFactoryOnly=true)
        val route=DigitalRouteSnapshot(1,DigitalDeviceIdentity(1,0,null),"synthetic",36,now,emptyList(),"virtual",virtualOnly=true)
        val plan=DigitalPlaybackPlan(1,route,RouteConfirmation.STRICT_BEFORE_PAYLOAD,DigitalTransport.CUSTOM_IEC,
            carrier.encoding,carrier.sampleRate,carrier.channelMask,if(isAc3) MimeTypes.AUDIO_AC3 else MimeTypes.AUDIO_E_AC3,customIecEnabled=true)
        val control=IecVirtualControl.createForVirtualTests()
        control.setWriteAllowance(0)
        val failure=AtomicReference<DigitalFailure?>()
        val component=IecPlaybackComponent(request,plan,null,attrs,Handler(Looper.getMainLooper()),{ 1 },
            onFailure={ failure.set(it) },virtualControl=control)
        var playback: UsbDacPlayback?=null
        var activity: IecFocusTestActivity?=null
        try {
            phase="foreground Activity resume and window focus"
            activity=instrumentation.startActivitySync(Intent(instrumentation.context,IecFocusTestActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as IecFocusTestActivity
            focusState={ "resumed=${activity?.resumed}, focused=${activity?.focused}" }
            waitFor { activity?.let { it.resumed && it.focused }==true }
            phase="focus-enabled Player setup"
            instrumentation.runOnMainSync {
                val denied=runCatching { UsbDacPlayer.Builder(context).installIecComponent(component).selectInstalledIec().build() }
                assertTrue(denied.isFailure)
                assertEquals(0,component.audit.snapshot().nativeLoadAttempts)
                assertEquals(0,component.audit.snapshot().physicalTrackAttempts)
                playback=UsbDacPlayer.Builder(context).setEnginePolicy(EnginePolicy(CustomIecPolicy(true,setOf(codec.name))))
                    .installIecComponent(component).selectInstalledIec().build()
                requireNotNull(playback).player.addListener(object : Player.Listener {
                    override fun onPlayerError(error: PlaybackException) { playerError.set(error) }
                })
                requireNotNull(playback).player.setMediaItem(MediaItem.fromUri(uri)); requireNotNull(playback).player.prepare(); requireNotNull(playback).player.play()
            }
            phase="first output (activity resumed=${activity?.resumed}, focused=${activity?.focused})"
            waitFor { control.target!=null }
            assertTrue("configured Player must replay its generated audio session",(control.audioSessionId() ?: 0)>0)
            control.confirmRoute()
            Thread.sleep(100)
            assertEquals(0L,control.submittedBytes())
            instrumentation.runOnMainSync { assertFalse(requireNotNull(playback).player.playbackState==Player.STATE_ENDED) }
            control.setWriteAllowance(if(drainOnly) 4096 else 16)
            if(drainOnly) {
                var ended=false
                phase="EOS drain"
                waitFor {
                    control.target?.let { target -> target.present(target.submittedBytes()/4) }
                    instrumentation.runOnMainSync { ended=requireNotNull(playback).player.playbackState==Player.STATE_ENDED }
                    ended
                }
                assertEquals(0,component.audit.snapshot().physicalTrackAttempts)
                return
            }
            waitFor { control.submittedBytes()>0 }
            val before=control.submittedBytes()
            assertTrue(before%4L==0L)
            val firstTarget=control.target
            phase="source seek and retirement"
            instrumentation.runOnMainSync {
                val player=requireNotNull(playback).player
                assertTrue("MP4 must expose a real seekable source",player.isCurrentMediaItemSeekable)
                player.seekTo(320L)
            }
            waitFor { control.target!=null && control.target!==firstTarget }
            control.confirmRoute()
            phase="post-seek output"
            waitFor { control.submittedBytes()>0 }
            control.invalidateRoute()
            phase="route loss"
            val stoppedAt=control.submittedBytes()
            waitFor { failure.get()!=null }
            Thread.sleep(100)
            assertEquals(stoppedAt,control.submittedBytes())
            assertEquals(DigitalFailure.ROUTE_MISMATCH,failure.get())
            assertEquals(0,component.audit.snapshot().physicalTrackAttempts)
        } finally {
            instrumentation.runOnMainSync { playback?.release() }
            instrumentation.runOnMainSync { activity?.finish() }
            input.delete()
        }
    }
}
