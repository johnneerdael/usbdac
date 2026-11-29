package dev.usbdac.formats.gme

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

/** Null interval uses the documented metadata/loop/estimated presentation policy. */
public data class GmeSelection(val intervalFrames: Long? = null, val logicalProgram: Int? = null) {
    init { require((intervalFrames == null || intervalFrames in 1..(Int.MAX_VALUE.toLong()/2)) && (logicalProgram == null || logicalProgram in 0..4095)) }
}

@OptIn(UnstableApi::class)
public class GmeBackend(selections: Map<String,GmeSelection> = emptyMap()) : NativeAudioBackendRegistration {
    private val choices=selections.toMap().also { require(it.size<=256 && it.keys.all { key -> key.isNotBlank() && key.length<=256 }) }
    override val id="gme-0.6.5-nuked-psg-nsf"
    override val requiresOrderedPreparation=true
    override fun recognizes(prefix: ByteArray)=probe(prefix)==NativeBackendProbe.CANDIDATE
    private fun gzipProbe(prefix: ByteArray): NativeBackendProbe {
        val more = NativeBackendProbe.NEED_UP_TO_1084
        if (prefix.size < 10) return more
        if (prefix[2].toInt() and 255 != 8 || prefix[3].toInt() and 0xe0 != 0) return NativeBackendProbe.NOT_CANDIDATE
        val flags = prefix[3].toInt() and 255
        var at = 10
        if (flags and 4 != 0) {
            if (at + 2 > prefix.size) return more
            val length = (prefix[at].toInt() and 255) or ((prefix[at + 1].toInt() and 255) shl 8)
            at += 2 + length
            if (at > prefix.size) return more
        }
        for (flag in listOf(8, 16)) if (flags and flag != 0) {
            while (at < prefix.size && prefix[at] != 0.toByte()) at++
            if (at == prefix.size) return more
            at++
        }
        if (flags and 2 != 0) at += 2
        if (at >= prefix.size) return more
        val inflater = java.util.zip.Inflater(true)
        return try {
            inflater.setInput(prefix, at, prefix.size - at)
            val output = ByteArray(4)
            var count = 0
            while (count < output.size && !inflater.needsInput() && !inflater.finished() && !inflater.needsDictionary()) {
                val produced = inflater.inflate(output, count, output.size - count)
                if (produced == 0) break
                count += produced
            }
            when {
                count == 4 && output.contentEquals(byteArrayOf(0x56, 0x67, 0x6d, 0x20)) -> NativeBackendProbe.CANDIDATE
                count == 4 || inflater.finished() || inflater.needsDictionary() -> NativeBackendProbe.NOT_CANDIDATE
                else -> more
            }
        } catch (_: java.util.zip.DataFormatException) { NativeBackendProbe.NOT_CANDIDATE }
        finally { inflater.end() }
    }
    override fun probe(prefix: ByteArray): NativeBackendProbe {
        fun starts(s: String)=prefix.size>=s.length && s.indices.all { prefix[it]==s[it].code.toByte() }
        if (prefix.size >= 2 && prefix[0] == 0x1f.toByte() && prefix[1] == 0x8b.toByte()) return gzipProbe(prefix)
        return if(starts("Vgm ") || starts("NESM\u001a") || starts("NSFE") || starts("SNES-SPC700 Sound File Data v0.30") ||
            starts("GBS") || starts("HESM") || starts("ZXAYEMUL") || starts("KSCC") || starts("KSSX") || starts("SAP\r\n"))
            NativeBackendProbe.CANDIDATE else NativeBackendProbe.NOT_CANDIDATE
    }
    override fun inspect(request: NativeBackendRequest): NativeBackendInspection {
        val selection=request.associationKey?.let { choices[it] } ?: GmeSelection()
        val evidence=inspectSource(request,selection)
        return object:NativeBackendInspection {
            private var used=false
            @Synchronized override fun commit():PreparedNativeAudioInput { check(!used);used=true;return Prepared(request,selection,evidence,id) }
            @Synchronized override fun close(){used=true}
        }
    }
    override fun prepare(request:NativeBackendRequest):PreparedNativeAudioInput=inspect(request).use { it.commit() }

    private data class Evidence(val receipt:LocalResourceReceipt,val hash:String,val kind:GmeSourceProfile,
                                val logical:Int,val logicalCount:Int,val physicalCount:Int,val physical:Int)
    private fun inspectSource(request:NativeBackendRequest, selection:GmeSelection):Evidence {
        val root=request.input;root.validateIdentity();val receipt=root.resourceReceipt();val length=root.grantedLength()
        if(length !in 1L..(64L*1024*1024) || receipt.grantLength!=length)throw NativeBackendFailure("resource_limit",false)
        val digest=MessageDigest.getInstance("SHA-256");val nsfe=java.io.ByteArrayOutputStream();val chunk=ByteArray(65536);var position=0L
        val head=ByteArray(minOf(length,128L).toInt());var headUsed=0
        while(position<length){
            if(request.cancelled())throw NativeBackendFailure("cancelled",false)
            val want=minOf(chunk.size.toLong(),length-position).toInt();val n=root.readAt(position,chunk,0,want)
            if(n<=0||n>want)throw NativeBackendFailure("source_io",false)
            digest.update(chunk,0,n)
            if(headUsed<head.size){val copy=minOf(n,head.size-headUsed);chunk.copyInto(head,headUsed,0,copy);headUsed+=copy}
            if(length<=1048576)nsfe.write(chunk,0,n)
            position+=n
        }
        root.validateIdentity();if(root.resourceReceipt()!=receipt)throw NativeBackendFailure("source_changed",false)
        val hash=digest.digest().joinToString(""){"%02x".format(it.toInt() and 255)}
        val extended = head.size >= 2 && head[0] == 0x1f.toByte() && head[1] == 0x8b.toByte() ||
            (head.size >= 0x30 && String(head, 0, 4, Charsets.US_ASCII) == "Vgm " && (0x2c..0x2f).any { head[it] != 0.toByte() }) ||
            listOf("SNES-SPC700 Sound File Data v0.30", "GBS", "HESM", "ZXAYEMUL", "KSCC", "KSSX", "SAP\r\n")
                .any { signature -> head.size >= signature.length && signature.indices.all { head[it] == signature[it].code.toByte() } }
        if (extended) {
            val borrowed = GmeBorrowedInput(root, receipt) { request.cancelled() }
            val session = try { GmeSession.prepareBorrowed(borrowed, GmePlan(1)) }
                catch (error: GmeException) { borrowed.close(); throw NativeBackendFailure(error.reason, false).also { it.initCause(error) } }
            try {
                val table = session.programs()
                val info = session.info()
                if (info.sourceSha256 != hash) throw NativeBackendFailure("source_changed", false)
                val logical = selection.logicalProgram ?: table.defaultPhysical
                if (logical !in 0 until table.logicalCount) throw NativeBackendFailure("invalid_subsong", false)
                val physical = session.program(logical).physical
                return Evidence(receipt, hash, table.profile, logical, table.logicalCount, table.physicalCount, physical)
            } finally { session.closeBorrowed() }
        }
        fun u8(index:Int)=head.getOrNull(index)?.toInt()?.and(255) ?: throw NativeBackendFailure("invalid_or_unsupported",false)
        val kind=when {
            head.size>=4 && String(head,0,4,Charsets.US_ASCII)=="Vgm " -> GmeSourceProfile.VGM_PSG
            head.size>=5 && head.copyOfRange(0,5).contentEquals(byteArrayOf(0x4e,0x45,0x53,0x4d,0x1a)) -> GmeSourceProfile.NSF1_NTSC_APU
            head.size>=4 && String(head,0,4,Charsets.US_ASCII)=="NSFE" -> GmeSourceProfile.NSFE_NTSC_APU
            else -> throw NativeBackendFailure("profile_unqualified",false)
        }
        var physicalCount=1;var defaultPhysical=0;var mapping=intArrayOf(0)
        if(kind==GmeSourceProfile.NSF1_NTSC_APU) {
            if(head.size<128 || u8(5)!=1 || u8(6)==0 || u8(7) !in 1..u8(6))throw NativeBackendFailure("profile_unqualified",false)
            physicalCount=u8(6);defaultPhysical=u8(7)-1;mapping=IntArray(physicalCount){it}
        } else if(kind==GmeSourceProfile.NSFE_NTSC_APU) {
            if(length>1048576)throw NativeBackendFailure("resource_limit",false)
            val bytes=nsfe.toByteArray();var p=4;var info=false;var data=false;var end=false;var playlist:IntArray?=null;var chunks=0
            fun le32(at:Int):Long { if(at<0 || at>bytes.size-4)throw NativeBackendFailure("invalid_or_unsupported",false)
                return (0..3).fold(0L){v,i->v or ((bytes[at+i].toLong() and 255) shl (8*i))} }
            while(p<bytes.size){if(++chunks>64 || p>bytes.size-8)throw NativeBackendFailure("invalid_or_unsupported",false)
                val count=le32(p);val tag=String(bytes,p+4,4,Charsets.US_ASCII);p+=8
                if(count>bytes.size-p)throw NativeBackendFailure("invalid_or_unsupported",false)
                val n=count.toInt()
                when(tag){"INFO"->{if(info||data||n !in 10..16)throw NativeBackendFailure("invalid_or_unsupported",false);physicalCount=bytes[p+8].toInt() and 255;defaultPhysical=bytes[p+9].toInt() and 255;if(physicalCount==0||defaultPhysical>=physicalCount)throw NativeBackendFailure("invalid_or_unsupported",false);info=true}
                    "DATA"->{if(!info||data||n==0)throw NativeBackendFailure("invalid_or_unsupported",false);data=true}
                    "plst"->{if(!info||playlist!=null||n !in 1..4096)throw NativeBackendFailure("invalid_or_unsupported",false);playlist=IntArray(n){bytes[p+it].toInt() and 255}}
                    "NEND"->{if(!info||!data||end||n!=0||p!=bytes.size)throw NativeBackendFailure("invalid_or_unsupported",false);end=true}
                };p+=n;if(end)break
            }
            if(!info||!data||!end)throw NativeBackendFailure("invalid_or_unsupported",false)
            mapping=playlist ?: IntArray(physicalCount){it}
            if(mapping.any { it !in 0 until physicalCount })throw NativeBackendFailure("invalid_or_unsupported",false)
        }
        val defaultLogical=mapping.indexOf(defaultPhysical).let { if(it<0)0 else it }
        val logical=selection.logicalProgram ?: defaultLogical
        if(logical !in mapping.indices)throw NativeBackendFailure("invalid_subsong",false)
        return Evidence(receipt,hash,kind,logical,mapping.size,physicalCount,mapping[logical])
    }
    private class Prepared(private val request:NativeBackendRequest,private val selection:GmeSelection,
                           private val source:Evidence,id:String):PreparedNativeAudioInput {
        private val maxFrames=selection.intervalFrames ?: (Int.MAX_VALUE.toLong()/2)
        private val settings=MessageDigest.getInstance("SHA-256").digest("gme:0.6.5:${source.hash}:${source.kind}:${source.logical}:${source.physical}:${selection.intervalFrames?:"auto-metadata-loop2-estimate150-fade8-v1"}:48k:nuked:canonical1024-end-v1".toByteArray())
            .joinToString(""){"%02x".format(it.toInt() and 255)}
        override val descriptor=NativeBackendDescriptor(id,source.kind.name,"audio/x-gme",48000,2,16,C.TIME_UNSET,
            NativePcmNumericKind.SIGNED_MSB_INT32,null,false,"rendered","engine_stereo_fl_fr",0,listOf(1,2),null,
            NativeBackendLength.RenderBounded(maxFrames),"GME",16,"0.6.5",settings,"RECREATE_REPLAY",true)
        @Volatile private var session:GmeSession?=null
        @Volatile private var cancelled=false
        private var retirementFailure:Throwable?=null;private var closed=false;private var epoch=0L;private var nativeEpoch=0L
        private var frame=0L;private var ended=false;private var evidence:String?=null;private var policyEnd=maxFrames;private var fadeStart=maxFrames;private var observedEnd:Long?=null
        private fun validateRoot(){if(cancelled||request.cancelled())throw NativeBackendFailure("cancelled",false)
            request.input.validateIdentity();if(request.input.resourceReceipt()!=source.receipt)throw NativeBackendFailure("source_changed",false)}
        private inline fun <T> native(block:()->T):T=try{block()}catch(e:GmeException){throw NativeBackendFailure(e.reason,false).also { it.initCause(e) }}
        override fun activate(){check(!closed&&session==null);validateRoot();val borrow=GmeBorrowedInput(request.input,source.receipt){cancelled||request.cancelled()}
            val created=try{native{GmeSession.prepareBorrowed(borrow,GmePlan(maxFrames))}}catch(t:Throwable){borrow.close();if(t is NativeBackendFailure && t.reason=="retirement_failed")retirementFailure=t;throw t}
            session=created
            try { val table=native{created.programs()};val before=native{created.info()}
                if(table.profile!=source.kind || table.logicalCount!=source.logicalCount || table.physicalCount!=source.physicalCount || before.sourceSha256!=source.hash)
                    throw NativeBackendFailure("source_changed",false)
                nativeEpoch=1;native{created.select(source.logical,nativeEpoch)}
                val selected=native{created.selectedProgramInfo()};if(selected.logical!=source.logical||selected.physical!=source.physical)throw NativeBackendFailure("program_mismatch",false)
                val current=native{created.info()};var policy="explicit";var capped=false
                if(selection.intervalFrames!=null){policyEnd=selection.intervalFrames;fadeStart=policyEnd}
                else {
                    val metadata=selected.sourceTimeMs?.takeIf{it>0} ?: current.lengthMs.takeIf{it>0}
                    val estimate=when {
                        metadata!=null->{policy="metadata";metadata.toLong()*48}
                        current.introMs>=0 && current.loopMs>0->{policy="loop2";(current.introMs.toLong()+2L*current.loopMs)*48}
                        else->{policy="estimate150_fade8";158L*48000}
                    }
                    val limit=600L*48000
                    capped=policy!="metadata" && estimate>limit
                    policyEnd=if(capped)limit else estimate
                    if(policyEnd !in 1..maxFrames)throw NativeBackendFailure("duration_unavailable",false)
                    fadeStart=if(policy=="estimate150_fade8")150L*48000 else policyEnd
                }
                native { created.configureTermination(selection.intervalFrames == null, policyEnd) }
                validateRoot();frame=0;ended=false;observedEnd=null
                val firmware = if (source.kind == GmeSourceProfile.KSS) " firmware=libgme_minimal_bios_stub external_firmware=unavailable" else ""
                evidence="profile=${source.kind} logical=${source.logical} physical=${source.physical} policy=$policy frames=$policyEnd capped=$capped fade=${policyEnd-fadeStart} quantum=1024$firmware"
            } catch(t:Throwable){try{created.closeBorrowed();session=null}catch(close:Throwable){retirementFailure=close;t.addSuppressed(close)};throw t}
        }
        override fun activationEvidence()=evidence
        override fun next():NativeNormalizedBlock? {
            if(ended)return null;if(cancelled||request.cancelled())throw NativeBackendFailure("cancelled",false)
            val current=session ?: throw NativeBackendFailure("engine_not_activated",false)
            val result=native{current.renderWithTermination(1024)}
            val status=result.termination
            if(status.ceiling!=policyEnd || status.automatic!=(selection.intervalFrames==null) || status.consumed!=frame)
                throw NativeBackendFailure("invalid_termination",false)
            val samples=result.samples ?: run {
                if(status.endpoint!=frame || status.reason==0)throw NativeBackendFailure("invalid_termination",false)
                ended=true;observedEnd=frame
                evidence="${evidence ?: ""} terminal=${if(status.reason==2) "engine_observed_block" else "policy_interval"} renderedEnd=$frame sourcePrefix=unavailable"
                return null
            }
            if(samples.isEmpty() || samples.size%2!=0 || samples.size>2048)throw NativeBackendFailure("invalid_render_block",false)
            val frames=samples.size/2;if(frames.toLong()>policyEnd-frame)throw NativeBackendFailure("invalid_render_block",false)
            if(status.endpoint!=null && frame+frames>status.endpoint)throw NativeBackendFailure("invalid_termination",false)
            val bytes=ByteBuffer.allocate(samples.size*4).order(ByteOrder.LITTLE_ENDIAN)
            samples.forEachIndexed{i,sample->val at=frame+i/2;val value=if(at>=fadeStart && fadeStart<policyEnd)
                (sample.toLong()*(policyEnd-at)/(policyEnd-fadeStart)).toInt() else sample.toInt();bytes.putInt(value shl 16)}
            native{current.consume(frames)};val start=frame;frame+=frames
            return NativeNormalizedBlock(epoch,start,frames,NativePcmNumericKind.SIGNED_MSB_INT32,bytes.array(),2,NativeSpanProof.RenderedEngineSpan(start,frames))
        }
        override fun seek(targetFrame:Long,nextEpoch:Long):NativeSeekResult {
            if(targetFrame<0||nextEpoch<=epoch||nextEpoch==Long.MAX_VALUE)throw NativeBackendFailure("invalid_seek",false)
            val current=session ?: throw NativeBackendFailure("engine_not_activated",false)
            val target=targetFrame.coerceAtMost(policyEnd)
            nativeEpoch=Math.addExact(nativeEpoch,1)
            val status=native{current.seekWithTermination(target,nativeEpoch)}
            val actual=status.consumed
            if(status.ceiling!=policyEnd || status.automatic!=(selection.intervalFrames==null) || actual>target ||
                (actual<target && status.endpoint!=actual))throw NativeBackendFailure("invalid_seek_landing",false)
            epoch=nextEpoch;frame=actual;ended=status.endpoint==actual
            observedEnd=if(ended)actual else null
            return NativeSeekResult(epoch,actual,ended,"RECREATE_REPLAY")
        }
        override fun retireDecoder(){val old=session ?: run { retirementFailure?.let{throw IOException("GME retirement failed",it)};return }
            try{old.closeBorrowed()}catch(t:Throwable){retirementFailure=t;throw IOException("GME retirement failed",t)};session=null;evidence=null}
        override fun reprepare(){check(session==null&&!closed);validateRoot();activate()}
        override fun cancel(){cancelled=true;try{session?.cancel()}finally{request.input.cancel()}}
        override fun close(){if(!closed){retireDecoder();closed=true}}
    }
}
