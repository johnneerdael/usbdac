package dev.usbdac.player

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/** Physical-only core factory; synthetic components cannot inject track or route observations. */
object CoreIecPhysicalFactory {
    private val tokens=AtomicLong(Long.MIN_VALUE)
    fun open(context: Context, auth: IecAuthorization, binding: IecFirstAuBinding, facts: IecSourceFacts,
        source: IecSourceCoordinator, device: AudioDeviceInfo, attrs: AudioAttributes, audioSessionId: Int,
        handler: Handler, onFailure: (String) -> Unit, onConfirmed: (Boolean) -> Unit, onRetired: () -> Unit, onEvidence: (IecPhysicalRouteEvidence) -> Unit,
        onConstructing: () -> Unit): CoreIecPhysicalOutput {
        fun checkCurrent() {
            val now=SystemClock.elapsedRealtime()
            check(auth.purpose!=IecPurpose.VIRTUAL_ONLY && auth.valid(now) && binding.matches(auth,facts,now))
            val expected=requireNotNull(auth.attachment)
            check(device.id==expected.id && device.type==expected.type && (if(Build.VERSION.SDK_INT>=28) device.address.orEmpty() else null)==expected.address)
            val current=(context.getSystemService(Context.AUDIO_SERVICE) as AudioManager).getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            check(current.any { it.id==expected.id && it.type==expected.type && (if(Build.VERSION.SDK_INT>=28) it.address.orEmpty() else null)==expected.address })
            val a=IecAttributes(attrs.usage,attrs.contentType,attrs.flags,if(Build.VERSION.SDK_INT>=29) attrs.allowedCapturePolicy else -1,
                if(Build.VERSION.SDK_INT>=32) attrs.spatializationBehavior else -1,if(Build.VERSION.SDK_INT>=32) attrs.isContentSpatialized else false,
                if(Build.VERSION.SDK_INT>=29) attrs.areHapticChannelsMuted() else false)
            check(a==auth.attributes)
        }
        require(audioSessionId>=0)
        val lease=source.physicalLease(auth)
        check(auth.refreshForOpen()); checkCurrent()
        val rate=auth.carrier.sampleRate
        val minimum=AudioTrack.getMinBufferSize(rate,AudioFormat.CHANNEL_OUT_STEREO,AudioFormat.ENCODING_IEC61937)
        check(minimum in 1..(2*1024*1024))
        val size=(maxOf(minimum,if(auth.codec==IecCodec.AC3) 6144 else 24576)+3) and -4
        val token=tokens.incrementAndGet(); check(token<0)
        check(lease.acquire(auth.routeGeneration,token)==DigitalOutputLeaseAttempt.ACQUIRED)
        var track: AudioTrack?=null
        var attempted=false
        try {
            checkCurrent(); onConstructing(); attempted=true
            val builder=AudioTrack.Builder().setAudioAttributes(attrs).setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_IEC61937)
                .setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
                .setTransferMode(AudioTrack.MODE_STREAM).setBufferSizeInBytes(size)
            if(audioSessionId!=0) builder.setSessionId(audioSessionId)
            track=builder.build()
            val created=track
            check(created.state==AudioTrack.STATE_INITIALIZED && created.sampleRate==rate && created.format.encoding==AudioFormat.ENCODING_IEC61937 &&
                created.format.channelMask==AudioFormat.CHANNEL_OUT_STEREO && created.bufferSizeInFrames>0 &&
                (audioSessionId==0 || created.audioSessionId==audioSessionId))
            checkCurrent(); check(created.setPreferredDevice(device))
            check(auth.physicalLedger.opened(token,facts.generation,SystemClock.elapsedRealtime()))
            return CoreIecPhysicalOutput(created,auth,source,facts.generation,lease,token,device,handler,onFailure,onConfirmed,onRetired,onEvidence)
        } catch(error: Throwable) {
            auth.physicalLedger.failed()
            val created=track
            if(created==null && !attempted) { lease.abandonUnopened(auth.routeGeneration,token); source.physicalRetirement(facts.generation,SystemClock.elapsedRealtime()); onRetired() }
            else if(created==null) { lease.beginRetirement(auth.routeGeneration,token); onFailure("RETIREMENT_UNRESOLVED") }
            else {
                lease.beginRetirement(auth.routeGeneration,token)
                val worker=Executors.newSingleThreadExecutor { r -> Thread(r,"usbdac-core-iec-open-cleanup").apply { isDaemon=true } }
                worker.execute {
                    val released=runCatching { created.release(); created.state==AudioTrack.STATE_UNINITIALIZED }.getOrDefault(false)
                    handler.post { if(released) { lease.onReleased(auth.routeGeneration,token); source.physicalRetirement(facts.generation,SystemClock.elapsedRealtime()); onRetired() } else onFailure("RETIREMENT_UNRESOLVED") }
                    worker.shutdown()
                }
            }
            throw error
        }
    }
}
