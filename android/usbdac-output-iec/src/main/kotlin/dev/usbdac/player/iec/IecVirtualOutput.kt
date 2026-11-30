package dev.usbdac.player.iec

import android.media.AudioDeviceInfo
import android.os.Handler
import android.os.SystemClock
import androidx.media3.common.PlaybackParameters
import androidx.media3.exoplayer.audio.AudioOutput
import dev.usbdac.player.IecAuthorization
import dev.usbdac.player.IecPurpose
import dev.usbdac.player.digital.DigitalDeviceIdentity
import dev.usbdac.player.digital.DigitalRouteSurface
import dev.usbdac.player.digital.DigitalCarrierClockEvidence
import java.nio.ByteBuffer

/** Library-owned virtual target: no AudioTrack, USB, device callback or physical evidence. */
internal class IecVirtualOutput(private val auth: IecAuthorization, private val rate: Int,
    private val identity: DigitalDeviceIdentity, private val handler: Handler, private val sessionId: Int, private val maxWriteBytes: Int = 16,
    private val nextAllowance: () -> Int = { maxWriteBytes }) : AudioOutput, DigitalRouteSurface, DigitalCarrierClockEvidence {
    init { require(auth.purpose==IecPurpose.VIRTUAL_ONLY && maxWriteBytes>0 && maxWriteBytes%4==0) }
    private val listeners=mutableSetOf<AudioOutput.Listener>()
    @Volatile private var route: DigitalDeviceIdentity?=null
    @Volatile private var routeCallback: (() -> Unit)?=null
    @Volatile private var closed=false
    private var active: ByteBuffer?=null
    private var started=false
    @Volatile private var submitted=0L
    fun submittedBytes(): Long = submitted
    @Volatile private var presented=0L
    fun confirm() { route=identity; routeCallback?.invoke() }
    fun invalidate() { route=null; routeCallback?.invoke() }
    fun present(frames: Long) { require(frames>=presented && frames<=submitted/4); presented=frames }
    override fun observed()=route
    override fun observationCoverage()="virtual_only"
    override fun attach(handler: Handler,onChanged: () -> Unit) { check(routeCallback==null); routeCallback=onChanged }
    override fun detach() { routeCallback=null }
    override fun retirementVerified()=closed
    override fun carrierClockReliable()=true
    override fun play() = Unit
    override fun pause() = Unit
    override fun write(buffer: ByteBuffer,encodedAccessUnitCount: Int,presentationTimeUs: Long): Boolean {
        check(!closed && encodedAccessUnitCount==1 && (active==null || active===buffer) && buffer.remaining()%4==0)
        active=buffer
        val allowance=nextAllowance()
        if(allowance<0) throw AudioOutput.WriteException(allowance,false)
        val n=minOf(buffer.remaining(),maxWriteBytes,allowance) and -4
        if(n==0) return false
        val reservation=auth.reserveVirtualWrite(SystemClock.elapsedRealtime(),n,!started) ?: error("virtual IEC budget unavailable")
        buffer.position(buffer.position()+n); check(auth.settleVirtualWrite(reservation,n.toLong()))
        if(n>0) started=true
        submitted+=n
        return if(!buffer.hasRemaining()) { active=null; started=false; true } else false
    }
    override fun flush() { active=null; started=false; submitted=0; presented=0 }
    override fun stop() = Unit
    override fun release() { if(!closed) { closed=true; handler.post { listeners.toList().forEach { it.onReleased() } } } }
    override fun setVolume(volume: Float) { require(volume==1f) }
    override fun isOffloadedPlayback()=false
    override fun getAudioSessionId()=sessionId
    override fun getSampleRate()=rate
    override fun getBufferSizeInFrames()=(maxWriteBytes/4).toLong()
    override fun getPositionUs()=presented*1_000_000L/rate
    override fun getPlaybackParameters()=PlaybackParameters.DEFAULT
    override fun isStalled()=false
    override fun addListener(listener: AudioOutput.Listener) { listeners+=listener }
    override fun removeListener(listener: AudioOutput.Listener) { listeners-=listener }
    override fun setPlaybackParameters(playbackParameters: PlaybackParameters) { require(playbackParameters==PlaybackParameters.DEFAULT) }
    override fun setOffloadDelayPadding(delayInFrames: Int,paddingInFrames: Int) { throw UnsupportedOperationException() }
    override fun setOffloadEndOfStream() { throw UnsupportedOperationException() }
    override fun attachAuxEffect(effectId: Int) { require(effectId==0) }
    override fun setAuxEffectSendLevel(level: Float) { require(level==0f) }
    override fun setPreferredDevice(device: AudioDeviceInfo?) { throw UnsupportedOperationException("virtual route has no physical device") }
}
