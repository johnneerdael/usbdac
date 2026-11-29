package dev.usbdac.formats.fluidsynth

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import dev.usbdac.formats.essential.*
import dev.usbdac.media3.NativePcmNumericKind
import dev.usbdac.sourceio.LocalResourceReceipt
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** A format-2 track is a separate pattern, not another concurrent track. */
public data class FluidSynthSelection(val pattern:Int=0) { init { require(pattern in 0..1023) } }

/** Score inspection is structural and never creates a synth or opens the font. */
@OptIn(UnstableApi::class)
public class FluidSynthBackend(context:Context,selections:Map<String,FluidSynthSelection> = emptyMap()):NativeAudioBackendRegistration {
    private val app=context.applicationContext
    private val choices=selections.toMap().also{require(it.size<=256 && it.keys.all{key->key.isNotBlank()&&key.length<=256})}
    override val id="fluidsynth-2.6.3-smf-sf2-q64"
    override val requiresOrderedPreparation=true
    override fun recognizes(prefix:ByteArray)=probe(prefix)==NativeBackendProbe.CANDIDATE
    override fun probe(prefix:ByteArray):NativeBackendProbe {
        if(prefix.size>=4 && prefix.copyOfRange(0,4).contentEquals("MThd".toByteArray()))return NativeBackendProbe.CANDIDATE
        if(prefix.size>=4 && prefix.copyOfRange(0,4).contentEquals("RIFF".toByteArray())) {
            if(prefix.size<12)return NativeBackendProbe.NEED_UP_TO_1084
            if(prefix.copyOfRange(8,12).contentEquals("RMID".toByteArray()))return NativeBackendProbe.CANDIDATE
        }
        return NativeBackendProbe.NOT_CANDIDATE
    }
    override fun inspect(request:NativeBackendRequest):NativeBackendInspection {
        val owner=request.input;owner.validateIdentity();val receipt=owner.resourceReceipt();val length=owner.grantedLength()
        if(length !in 22L..1048576L || receipt.grantLength!=length)throw NativeBackendFailure("resource_limit",false)
        val original=ByteArray(length.toInt());var offset=0
        while(offset<original.size){if(request.cancelled())throw NativeBackendFailure("cancelled",false)
            val n=owner.readAt(offset.toLong(),original,offset,original.size-offset);if(n<=0||n>original.size-offset)throw NativeBackendFailure("source_io",false);offset+=n}
        owner.validateIdentity();if(owner.resourceReceipt()!=receipt)throw NativeBackendFailure("source_changed",false)
        val choice=request.associationKey?.let { choices[it] } ?: FluidSynthSelection()
        val canonical=MidiCanonical.convert(original,choice.pattern)
        val timing=FluidSynthNativeInput.inspectScore(canonical.bytes)?:throw NativeBackendFailure("profile_unqualified",false)
        if(timing.size!=5 || timing[0] !in 1L..32767L || timing[1] !in 0L..8192L || timing[4]<=0)throw NativeBackendFailure("profile_unqualified",false)
        val hash=sha(original)
        return object:NativeBackendInspection {
            private var used=false
            @Synchronized override fun commit():PreparedNativeAudioInput{check(!used);used=true;return Prepared(app,request,receipt,original,canonical,hash,timing.copyOf(),id)}
            @Synchronized override fun close(){used=true}
        }
    }
    override fun prepare(request:NativeBackendRequest):PreparedNativeAudioInput=inspect(request).use{it.commit()}
    private class Prepared(private val context:Context,private val request:NativeBackendRequest,private val receipt:LocalResourceReceipt,
                           private val original:ByteArray,private val canonical:MidiCanonical.Score,private val hash:String,private val timing:LongArray,id:String):PreparedNativeAudioInput {
        private val settings=sha("fluidsynth-cd8b576:${BundledSoundFont.SHA256}:$hash:${sha(canonical.bytes)}:pattern=${canonical.selected}:48000:stereo:q64:gain005:poly128:noeffects".toByteArray())
        override val descriptor=NativeBackendDescriptor(id,"${canonical.container}/SMF${canonical.format}","audio/midi",48000,2,32,C.TIME_UNSET,
            NativePcmNumericKind.IEEE_FLOAT32,null,false,"rendered","synth_stereo_fl_fr",0,listOf(1,2),null,
            NativeBackendLength.RenderBounded(timing[4]),"FLUIDSYNTH",null,"2.6.3",settings,"RECREATE_REPLAY",true,
            sourceTracks=canonical.tracks.takeIf { it<=64 })
        @Volatile private var session:FluidSynthSession?=null;@Volatile private var cancelled=false
        private var retirementFailure:Throwable?=null;private var closed=false;private var active=false;private var epoch=0L;private var frame=0L;private var ended=false;private var observedEnd:Long?=null
        private fun root(){if(cancelled||request.cancelled())throw NativeBackendFailure("cancelled",false)
            request.input.validateIdentity();if(request.input.resourceReceipt()!=receipt || request.input.grantedLength()!=original.size.toLong())throw NativeBackendFailure("source_changed",false)
            val digest=MessageDigest.getInstance("SHA-256");val buffer=ByteArray(65536);var offset=0
            while(offset<original.size){if(cancelled||request.cancelled())throw NativeBackendFailure("cancelled",false)
                val wanted=minOf(buffer.size,original.size-offset);val n=request.input.readAt(offset.toLong(),buffer,0,wanted)
                if(n<=0||n>wanted)throw NativeBackendFailure("source_io",false);digest.update(buffer,0,n);offset+=n}
            request.input.validateIdentity()
            if(request.input.resourceReceipt()!=receipt || digest.digest().joinToString(""){"%02x".format(it.toInt() and 255)}!=hash)throw NativeBackendFailure("source_changed",false)
        }
        private fun <T> await(stage:java.util.concurrent.CompletionStage<T>):T = try{stage.toCompletableFuture().get(95,TimeUnit.SECONDS)}
            catch(e:ExecutionException){val cause=e.cause?:e;val reason=when(cause){
                is FluidSynthFailure.ResourceBusy->"resource_busy";is FluidSynthFailure.ResourceLimit->"resource_limit"
                is FluidSynthFailure.Asset->"needs_asset";is FluidSynthFailure.Cancelled->"cancelled"
                is FluidSynthFailure.UnsupportedSource->"profile_unqualified";else->"fluidsynth_failure"}
                throw NativeBackendFailure(reason,false).also{it.initCause(cause)}}
            catch(e:TimeoutException){throw NativeBackendFailure("operation_timeout",false).also{it.initCause(e)}}
            catch(e:InterruptedException){Thread.currentThread().interrupt();throw NativeBackendFailure("cancelled",false).also{it.initCause(e)}}
        override fun activate(){check(!closed&&session==null);root();val created=FluidSynthSession(context,canonical.bytes);session=created
            try{await(created.prepared);val actual=await(created.timeline())
                if(actual.scoreEndFrame!=timing[2]||actual.effectiveLastEventFrame!=timing[3]||actual.renderedEndFrame!=timing[4]||actual.emittedFrames!=0L)
                    throw NativeBackendFailure("score_timeline_mismatch",false)
                root();frame=0;ended=false;observedEnd=null;active=true
            }catch(t:Throwable){try{if(!created.closeBorrowed())throw IOException("FluidSynth retirement failed");session=null}catch(close:Throwable){retirementFailure=close;t.addSuppressed(close)};throw t}}
        override fun activationEvidence()=if(active) "fluidsynth=2.6.3 ${canonical.container}/SMF${canonical.format} pattern=${canonical.selected}/${canonical.programs} sf2=${BundledSoundFont.SHA256.take(16)} score=${hash.take(16)} q=64" else null
        override fun next():NativeNormalizedBlock? {if(ended)return null;if(cancelled||request.cancelled())throw NativeBackendFailure("cancelled",false)
            val current=session?:throw NativeBackendFailure("engine_not_activated",false);val block=await(current.pull())
            if(block.frames==0){if(frame!=timing[4])throw NativeBackendFailure("short_output",false);ended=true;observedEnd=frame;return null}
            if(block.frames !in 1..1024 || block.frames.toLong()>timing[4]-frame || !block.isCurrent())throw NativeBackendFailure("invalid_render_block",false)
            val values=block.copySamples();if(values.size!=block.frames*2)throw NativeBackendFailure("invalid_render_block",false)
            val out=ByteBuffer.allocate(values.size*4).order(ByteOrder.LITTLE_ENDIAN);values.forEach{out.putInt(it.toRawBits())}
            await(current.acknowledge(block,block.frames));val start=frame;frame+=block.frames
            return NativeNormalizedBlock(epoch,start,block.frames,NativePcmNumericKind.IEEE_FLOAT32,out.array(),2,NativeSpanProof.RenderedEngineSpan(start,block.frames))}
        override fun seek(targetFrame:Long,nextEpoch:Long):NativeSeekResult {
            if(targetFrame<0||nextEpoch<=epoch||nextEpoch==Long.MAX_VALUE)throw NativeBackendFailure("invalid_seek",false)
            val end=observedEnd;if(end!=null && targetFrame>=end){epoch=nextEpoch;frame=end;ended=true;return NativeSeekResult(epoch,end,true,"RECREATE_REPLAY")}
            if(targetFrame>1_440_000L)throw NativeBackendFailure("seek_unavailable",false)
            retireDecoder();activate();val current=checkNotNull(session);val deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(2)
            while(frame<targetFrame){if(cancelled||request.cancelled())throw NativeBackendFailure("cancelled",false)
                if(System.nanoTime()>deadline)throw NativeBackendFailure("seek_unavailable",false)
                val block=await(current.pull());if(block.frames==0){if(frame!=timing[4])throw NativeBackendFailure("short_output",false);ended=true;observedEnd=frame;break}
                val take=minOf(block.frames.toLong(),targetFrame-frame).toInt();await(current.acknowledge(block,take));frame+=take}
            epoch=nextEpoch;return NativeSeekResult(epoch,frame,ended,"RECREATE_REPLAY")
        }
        override fun retireDecoder(){val old=session?:run{retirementFailure?.let{throw IOException("FluidSynth retirement failed",it)};return}
            try{if(!old.closeBorrowed())throw IOException("FluidSynth retirement failed");val receipt=old.retirement
                if(receipt==null||!receipt.silenceVerified)throw IOException("FluidSynth cleanup was not verified")
            }catch(t:Throwable){retirementFailure=t;throw IOException("FluidSynth retirement failed",t)};session=null;active=false}
        override fun reprepare(){check(session==null&&!closed);root();activate()}
        override fun cancel(){cancelled=true;try{session?.cancel()}finally{request.input.cancel()}}
        override fun close(){if(!closed){retireDecoder();closed=true}}
    }
    private companion object { fun sha(value:ByteArray)=MessageDigest.getInstance("SHA-256").digest(value).joinToString(""){"%02x".format(it.toInt() and 255)} }
}
