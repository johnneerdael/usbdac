package dev.usbdac.formats.sid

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

/** Caller attestation is explicit; the PSID header cannot prove ROM independence. */
public data class SidSelection(val intervalFrames:Long?=null,val callerAttestsRomIndependent:Boolean=false,val song:Int?=null,
                               val romProvider:SidRomProvider?=null,val romIdentity:String?=null) {
    init { require((intervalFrames==null||intervalFrames>0) && (song==null || song in 1..256) &&
        ((romProvider==null && romIdentity==null) || (romProvider!=null && romIdentity?.matches(Regex("[0-9a-f]{64}"))==true))) }
}
@OptIn(UnstableApi::class)
public class SidBackend(selections:Map<String,SidSelection> = emptyMap(), defaultRomProvider:SidRomProvider?=null,
                        defaultRomIdentity:String?=null):NativeAudioBackendRegistration {
    private val choices=selections.toMap().also{require(it.size<=256 && it.keys.all{key->key.isNotBlank()&&key.length<=256})}
    private val defaultChoice=SidSelection(romProvider=defaultRomProvider,romIdentity=defaultRomIdentity)
    override val id="sidplayfp-3.1.2-psid2-pal-8580"
    override val requiresOrderedPreparation=true
    override fun recognizes(prefix:ByteArray)=probe(prefix)==NativeBackendProbe.CANDIDATE
    override fun probe(prefix:ByteArray):NativeBackendProbe {
        if(prefix.size<4)return NativeBackendProbe.NOT_CANDIDATE
        return if(String(prefix,0,4,Charsets.US_ASCII) in setOf("PSID","RSID")) NativeBackendProbe.CANDIDATE else NativeBackendProbe.NOT_CANDIDATE
    }
    override fun inspect(request:NativeBackendRequest):NativeBackendInspection {
        val choice=request.associationKey?.let{choices[it]} ?: defaultChoice
        if(!choice.callerAttestsRomIndependent && choice.romProvider==null)throw NativeBackendFailure("needs_asset",false)
        val source=inspectSource(request,choice)
        return object:NativeBackendInspection {
            private var used=false
            @Synchronized override fun commit():PreparedNativeAudioInput{check(!used);used=true;return Prepared(request,choice,source,id)}
            @Synchronized override fun close(){used=true}
        }
    }
    override fun prepare(request:NativeBackendRequest):PreparedNativeAudioInput=inspect(request).use{it.commit()}
    private data class Source(val receipt:LocalResourceReceipt,val hash:String,val songs:Int,val song:Int,val format:String)
    private fun inspectSource(request:NativeBackendRequest,choice:SidSelection):Source {
        val owner=request.input;owner.validateIdentity();val receipt=owner.resourceReceipt();val length=owner.grantedLength()
        if(length !in 124L..(8L*1024*1024)||receipt.grantLength!=length)throw NativeBackendFailure("resource_limit",false)
        val head=ByteArray(124);val digest=MessageDigest.getInstance("SHA-256");val chunk=ByteArray(65536);var position=0L;var copied=0
        while(position<length){if(request.cancelled())throw NativeBackendFailure("cancelled",false)
            val want=minOf(chunk.size.toLong(),length-position).toInt();val n=owner.readAt(position,chunk,0,want)
            if(n<=0||n>want)throw NativeBackendFailure("source_io",false);digest.update(chunk,0,n)
            if(copied<head.size){val k=minOf(n,head.size-copied);chunk.copyInto(head,copied,0,k);copied+=k};position+=n}
        owner.validateIdentity();if(owner.resourceReceipt()!=receipt)throw NativeBackendFailure("source_changed",false)
        val magic=String(head,0,4,Charsets.US_ASCII);if(magic=="RSID" && choice.romProvider==null)throw NativeBackendFailure("needs_asset",false)
        fun be16(p:Int)=((head[p].toInt() and 255) shl 8) or (head[p+1].toInt() and 255)
        val version=be16(4);val romBacked=choice.romProvider!=null
        if(magic !in setOf("PSID","RSID") || (!romBacked&&version!=2) || (romBacked&&version !in 2..4))throw NativeBackendFailure("profile_unqualified",false)
        val offset=be16(6);val load=be16(8);val init=be16(10);val play=be16(12);val count=be16(14);val first=be16(16)
        if(offset<124||offset>=length||count !in 1..256||first !in 1..count)
            throw NativeBackendFailure("invalid_or_unsupported",false)
        if(romBacked){
            if((be16(118) and 1)!=0 || head[122].toInt()!=0 || head[123].toInt()!=0)throw NativeBackendFailure("profile_unqualified",false)
            if(magic=="RSID" && (load!=0||play!=0||(18..21).any{head[it].toInt()!=0}))throw NativeBackendFailure("invalid_or_unsupported",false)
        } else {
            if(load==0||init==0||play==0 || length-offset>65536-load || init<load || init>=load+length-offset || play<load || play>=load+length-offset)
                throw NativeBackendFailure("invalid_or_unsupported",false)
            if(be16(118)!=0x24 || (18..21).any{head[it].toInt()!=0} || (120..123).any{head[it].toInt()!=0})throw NativeBackendFailure("profile_unqualified",false)
        }
        val song=choice.song?:first;if(song !in 1..count)throw NativeBackendFailure("invalid_subsong",false)
        return Source(receipt,digest.digest().joinToString(""){"%02x".format(it.toInt() and 255)},count,song,magic)
    }
    private class Prepared(private val request:NativeBackendRequest,private val choice:SidSelection,private val source:Source,id:String):PreparedNativeAudioInput {
        private val interval=choice.intervalFrames?:158L*48000
        private val fadeStart=if(choice.intervalFrames==null)150L*48000 else interval
        private val settings=MessageDigest.getInstance("SHA-256").digest("sid:3.1.2:${source.hash}:song=${source.song}:interval=$interval:policy=${if(choice.intervalFrames==null)"estimate150-fade8" else "explicit"}:rom=${choice.romIdentity?:"attested"}:pal:8580".toByteArray()).joinToString(""){"%02x".format(it.toInt() and 255)}
        override val descriptor=NativeBackendDescriptor(id,source.format,"audio/x-sid",48000,2,16,C.TIME_UNSET,
            NativePcmNumericKind.SIGNED_MSB_INT32,null,false,"rendered","sid_single_chip_mono_mirrored",0,listOf(1,2),null,
            NativeBackendLength.RenderBounded(interval),"SID",16,"3.1.2",settings,"RECREATE_REPLAY",true)
        @Volatile private var session:SidSession?=null;@Volatile private var cancelled=false
        private var retirementFailure:Throwable?=null;private var closed=false;private var active=false;private var epoch=0L;private var nativeEpoch=1L;private var frame=0L;private var ended=false
        private fun root(){if(cancelled||request.cancelled())throw NativeBackendFailure("cancelled",false);request.input.validateIdentity();if(request.input.resourceReceipt()!=source.receipt)throw NativeBackendFailure("source_changed",false)}
        private inline fun <T> native(block:()->T):T=try{block()}catch(e:SidException){
            val reason=when(e.message?.substringBefore(':')) {
                "NeedsAsset"->"needs_asset";"SourceChanged"->"source_changed";"SourceIO"->"source_io"
                "UnsupportedProfile"->"profile_unqualified";"InvalidSubsong"->"invalid_subsong"
                "Cancelled"->"cancelled";"SeekUnavailable"->"seek_unavailable";"RetirementFailed"->"retirement_failed"
                else->e.message?:"sid_failure"
            }
            throw NativeBackendFailure(reason,false).also{it.initCause(e)}
        }
        override fun activate(){check(!closed&&session==null);root();val borrow=SidBorrowedInput(request.input,source.receipt){cancelled||request.cancelled()}
            val grants=try{choice.romProvider?.open()}catch(t:Throwable){borrow.close();throw NativeBackendFailure("needs_asset",false).also{it.initCause(t)}}
            if(grants!=null && grants.identity!=choice.romIdentity){grants.close();borrow.close();throw NativeBackendFailure("source_changed",false)}
            val created=try{native{SidSession.prepareBorrowed(borrow,SidPlan(interval,choice.callerAttestsRomIndependent),grants)}}catch(t:Throwable){borrow.close();if(t is NativeBackendFailure && t.reason=="retirement_failed")retirementFailure=t;throw t}
            session=created
            try{var info=native{created.info()};if(info.sourceSha256!=source.hash||info.songs!=source.songs||info.installedSids!=1)throw NativeBackendFailure("source_changed",false)
                nativeEpoch=info.epoch;if(info.selectedSong!=source.song){nativeEpoch=Math.addExact(nativeEpoch,1);native{created.select(source.song,nativeEpoch)};info=native{created.info()}}
                if(info.selectedSong!=source.song)throw NativeBackendFailure("program_mismatch",false);root();frame=0;ended=false;active=true
            }catch(t:Throwable){try{created.closeBorrowed();session=null}catch(close:Throwable){retirementFailure=close;t.addSuppressed(close)};throw t}}
        override fun activationEvidence()=if(active) "sidplayfp=3.1.2 ${source.format} song=${source.song} rom=${if(choice.romProvider==null)"caller_attested" else "caller_provided"} policy=${if(choice.intervalFrames==null)"estimated_150s_fade_8s" else "explicit_interval"}" else null
        override fun next():NativeNormalizedBlock?{if(ended)return null;if(cancelled||request.cancelled())throw NativeBackendFailure("cancelled",false)
            val current=session?:throw NativeBackendFailure("engine_not_activated",false);val samples=native{current.render(1024)}?:run{ended=true;return null}
            if(samples.isEmpty()||samples.size%2!=0||samples.size>2048)throw NativeBackendFailure("invalid_render_block",false)
            val frames=samples.size/2;if(frames.toLong()>interval-frame)throw NativeBackendFailure("invalid_render_block",false)
            val out=ByteBuffer.allocate(samples.size*4).order(ByteOrder.LITTLE_ENDIAN);samples.forEachIndexed{i,sample->val at=frame+i/2
                val value=if(at>=fadeStart && fadeStart<interval)(sample.toLong()*(interval-at)/(interval-fadeStart)).toInt() else sample.toInt();out.putInt(value shl 16)}
            native{current.consume(frames)};val start=frame;frame+=frames
            return NativeNormalizedBlock(epoch,start,frames,NativePcmNumericKind.SIGNED_MSB_INT32,out.array(),2,NativeSpanProof.RenderedEngineSpan(start,frames))}
        override fun seek(targetFrame:Long,nextEpoch:Long):NativeSeekResult{if(targetFrame<0||nextEpoch<=epoch||nextEpoch==Long.MAX_VALUE)throw NativeBackendFailure("invalid_seek",false)
            val current=session?:throw NativeBackendFailure("engine_not_activated",false);val target=targetFrame.coerceAtMost(interval)
            nativeEpoch=Math.addExact(nativeEpoch,1);native{current.seek(target,nativeEpoch)};val actual=native{current.info()}.frame
            if(actual !in 0..interval)throw NativeBackendFailure("invalid_seek_landing",false)
            epoch=nextEpoch;frame=actual;ended=actual==interval;return NativeSeekResult(epoch,actual,ended,"RECREATE_REPLAY")}
        override fun retireDecoder(){val old=session?:run{retirementFailure?.let{throw IOException("SID retirement failed",it)};return}
            try{old.closeBorrowed()}catch(t:Throwable){retirementFailure=t;throw IOException("SID retirement failed",t)};session=null;active=false}
        override fun reprepare(){check(session==null&&!closed);root();activate()}
        override fun cancel(){cancelled=true;try{session?.cancel()}finally{request.input.cancel()}}
        override fun close(){if(!closed){retireDecoder();closed=true}}
    }
}
