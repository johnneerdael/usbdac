package dev.usbdac.player

import android.media.AudioFormat
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.security.MessageDigest
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.source.SampleStream

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class IecAuthorizationTest {
    private fun hash(bytes: ByteArray)=MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun record(source: IecAdmittedSource, bytes: ByteArray, ptsUs: Long) {
        source.record(ByteBuffer.allocate(bytes.size).put(bytes),ptsUs)
    }
    private fun bind(life: IecLifecycle, admission: IecAdmittedSource, outerUid: Any, bytes: ByteArray, ptsUs: Long): IecOccurrenceBinding {
        val child=object : SampleStream {
            var format=true
            override fun isReady()=true
            override fun maybeThrowError()=Unit
            override fun skipData(positionUs: Long)=0
            override fun readData(holder: FormatHolder, buffer: DecoderInputBuffer, readFlags: Int): Int {
                if(format) { format=false; holder.format=Format.Builder().setSampleMimeType("audio/ac3").build(); return C.RESULT_FORMAT_READ }
                buffer.ensureSpaceForWrite(bytes.size); buffer.data!!.put(bytes); buffer.timeUs=ptsUs
                return C.RESULT_BUFFER_READ
            }
        }
        val stream=AdmittedSampleStream(child,admission)
        val buffer=DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL)
        stream.readData(FormatHolder(),buffer,0); stream.readData(FormatHolder(),buffer,0)
        return requireNotNull(life.bindOccurrence(stream,outerUid,admission.windowSequence))
    }
    private val attrs=IecAttributes(1,2,0,1,0,false,true)
    private val carrier=IecCarrier(AudioFormat.ENCODING_IEC61937,48000,AudioFormat.CHANNEL_OUT_STEREO)
    private val policy=CustomIecPolicy(true,setOf("AC3"))
    private fun virtual()=IecRequest(IecPurpose.VIRTUAL_ONLY,"player","plan",IecCodec.AC3,carrier,attrs,null,null,1,
        "content","action",1000,6144,1,contentUriSha256="b".repeat(64),virtualFactoryOnly=true)
    @Test fun missingPolicyAndLongQualificationLimitsAreRejected() {
        val r=virtual(); val live={ IecLiveFacts(policy,null,null,1) }
        try { IecCoreAuthority.issue(EnginePolicy(),r,0,liveFacts=live); fail("default policy") } catch (_:IllegalArgumentException) { }
        try { IecCoreAuthority.issue(EnginePolicy(policy),r.copy(byteCap=Long.MAX_VALUE),0,liveFacts=live); fail("unbounded") } catch (_:IllegalArgumentException) { }
        try { IecCoreAuthority.issue(EnginePolicy(policy),r.copy(deadlineMs=Long.MAX_VALUE),0,liveFacts=live); fail("unbounded") } catch (_:IllegalArgumentException) { }
    }
    @Test fun inFlightBytesAreAccountedAfterRevocationAndInvalidPartialFails() {
        var current=IecLiveFacts(policy,null,null,1)
        val auth=IecCoreAuthority.issue(EnginePolicy(policy),virtual(),0) { current }
        val pending=requireNotNull(auth.reserveWrite(1,16,true)); current=current.copy(routeGeneration=2)
        assertFalse(auth.valid(2)); assertTrue(auth.settleWrite(pending,8)); assertEquals(8,auth.submittedBytes()); assertEquals(1,auth.submittedBursts())
        assertNull(auth.reserveWrite(2,8,false))
        current=current.copy(routeGeneration=1); val next=requireNotNull(auth.reserveWrite(3,8,false))
        assertFalse(auth.settleWrite(next,3)); assertEquals(11,auth.submittedBytes())
    }
    @Test fun seekWitnessesAreOrderIndependentAndStaleSamePositionCannotEndNewEpoch() {
        val auth=IecCoreAuthority.issue(EnginePolicy(policy),virtual(),0) { IecLiveFacts(policy,null,null,1) }
        val lifecycle=IecLifecycle(auth); val key=Any()
        fun facts(epoch:Long): IecSourceFacts {
            val data=ByteArray(8); val admission=IecAdmittedSource("content","b".repeat(64),key,1)
            val binding=bind(lifecycle,admission,key,data,0)
            return IecSourceFacts(IecCodec.AC3,epoch,hash(data),"opaque",admission,binding,key,1,"track",1,0,0)
        }
        fun activate(epoch:Long) { val f=facts(epoch); val b=requireNotNull(lifecycle.bindFirst(f,1)); assertTrue(lifecycle.prepared(b,f,1)) }
        activate(1); val seek=requireNotNull(lifecycle.beginSeek(1,100,2))
        assertFalse(lifecycle.sourceSeekAck(seek,100,true,3)); assertTrue(lifecycle.retirement(seek,true,4)); activate(seek)
        val second=requireNotNull(lifecycle.beginSeek(2,100,5)); assertFalse(lifecycle.retirement(seek,true,6))
        assertFalse(lifecycle.retirement(second,true,6)); assertTrue(lifecycle.sourceSeekAck(second,100,true,7)); activate(second)
        lifecycle.failSeek(seek); assertEquals(IecLifecycle.State.ACTIVE,lifecycle.snapshot().state)
        assertNull(lifecycle.beginSeek(2,100,8))
    }
    @Test fun virtualAttemptCannotBecomePhysicalQualification() {
        val auth=IecCoreAuthority.issue(EnginePolicy(policy),virtual(),0) { IecLiveFacts(policy,null,null,1) }
        val write=requireNotNull(auth.reserveWrite(1,4,true)); assertTrue(auth.settleWrite(write,4))
        var completion: IecCompletedPhysicalAttempt?=null
        auth.physicalLedger.onCompletion { completion=it }
        auth.physicalLedger.opened(1,1,1); auth.physicalLedger.confirmed(1,1,1); auth.physicalLedger.drained(1,1,true,2); auth.physicalLedger.retired(1,1,3)
        assertNull(completion)
    }
    @Test fun physicalCompletionIsSingleUseAndFreshAttachmentIsSeparateFromStableRecord() {
        val attach=IecAttachment(9,9,"hdmi-1"); val route=IecStableRoute("model","firmware","direct","settings-1")
        val row=IecProfileRow(carrier,setOf(IecCodec.AC3),0,attach,"qualified public profile")
        val request=IecRequest(IecPurpose.PHYSICAL_QUALIFICATION_ATTEMPT,"player","plan",IecCodec.AC3,carrier,attrs,attach,route,4,
            "quiet-content","attempt",1000,6144,1,contentUriSha256="b".repeat(64),contentFirstAuSha256="a".repeat(64),contentAuSha256=listOf("a".repeat(64)),selectedProfiles=listOf(row),explicitQualificationAction=true)
        var live=IecLiveFacts(policy,attach,route,4,listOf(row))
        val auth=IecCoreAuthority.issue(EnginePolicy(policy),request,0) { live }
        val write=requireNotNull(auth.reserveWrite(1,4,true)); assertTrue(auth.settleWrite(write,4))
        var completion: IecCompletedPhysicalAttempt?=null
        auth.physicalLedger.onCompletion { completion=it }
        auth.physicalLedger.retired(1,1,2); auth.physicalLedger.retired(1,1,3)
        assertNull(completion) // a submitted prefix without source coverage and measured drain is insufficient
        live=live.copy(attachment=attach.copy(id=10)); assertFalse(auth.valid(4))
    }
    @Test fun physicalManifestChecksEveryAuOrdinalBeforeCommit() {
        val attach=IecAttachment(9,9,"hdmi-1"); val route=IecStableRoute("model","firmware","direct","settings")
        val row=IecProfileRow(carrier,setOf(IecCodec.AC3),0,attach,"selected device")
        val firstData=ByteArray(8); val secondData=ByteArray(8) { 1 }
        val firstHash=hash(firstData); val secondHash=hash(secondData)
        val request=IecRequest(IecPurpose.PHYSICAL_QUALIFICATION_ATTEMPT,"player","plan",IecCodec.AC3,carrier,attrs,attach,route,4,
            "content","attempt",1000,12288,2,contentUriSha256="b".repeat(64),contentFirstAuSha256=firstHash,
            contentAuSha256=listOf(firstHash,secondHash),selectedProfiles=listOf(row),explicitQualificationAction=true)
        val auth=IecCoreAuthority.issue(EnginePolicy(policy),request,0) { IecLiveFacts(policy,attach,route,4,listOf(row)) }
        val life=IecLifecycle(auth); val uid=Any(); val admission=IecAdmittedSource("content","b".repeat(64),uid,7)
        val binding=bind(life,admission,uid,firstData,0)
        val first=IecSourceFacts(IecCodec.AC3,1,firstHash,"occ",admission,binding,uid,7,"track",1,0,0)
        val bound=requireNotNull(life.bindFirst(first,1)); assertTrue(life.prepared(bound,first,1)); assertTrue(life.commitAu(first))
        val second=first.copy(sampleIndex=1536,sourcePtsUs=32000)
        record(admission,secondData,32000)
        assertFalse(life.checkAu(second)); assertTrue(life.checkAu(second.copy(payloadSha256=secondHash)))
        assertFalse(life.checkAu(second.copy(admission=IecAdmittedSource("content","b".repeat(64),uid,7),payloadSha256=secondHash)))
    }
    @Test fun staleLegAndMissingRequiredSeekCannotComplete() {
        val attach=IecAttachment(9,9,"hdmi-1"); val route=IecStableRoute("model","firmware","direct","settings")
        val row=IecProfileRow(carrier,setOf(IecCodec.AC3),0,attach,"selected device")
        val hash="a".repeat(64)
        val action=IecSeekAction(7,100,0,hash)
        val request=IecRequest(IecPurpose.PHYSICAL_QUALIFICATION_ATTEMPT,"player","plan",IecCodec.AC3,carrier,attrs,attach,route,4,
            "content","attempt",1000,6144,1,contentUriSha256="b".repeat(64),contentFirstAuSha256=hash,
            contentAuSha256=listOf(hash),selectedProfiles=listOf(row),explicitQualificationAction=true,
            permittedSeekActions=listOf(action),requiredSeekActionIds=setOf(7))
        val auth=IecCoreAuthority.issue(EnginePolicy(policy),request,0) { IecLiveFacts(policy,attach,route,4,listOf(row)) }
        val reservation=requireNotNull(auth.reserveWrite(1,4,true)); assertTrue(auth.settleWrite(reservation,4))
        var completion: IecCompletedPhysicalAttempt?=null
        val ledger=auth.physicalLedger; ledger.onCompletion { completion=it }
        ledger.opened(11,1,1); ledger.confirmed(11,1,1); ledger.accepted(11,1,4); ledger.covered(11,1,0)
        ledger.drained(11,1,true,2); ledger.retired(99,1,3); ledger.retired(11,1,4)
        assertNull(completion)
    }
    @Test fun admittedWriteCanSettleOriginalOrdinalAfterSeekInvalidation() {
        val attach=IecAttachment(9,9,"hdmi-1"); val route=IecStableRoute("model","firmware","direct","settings")
        val row=IecProfileRow(carrier,setOf(IecCodec.AC3),0,attach,"selected device")
        val a=ByteArray(8); val b=ByteArray(8) { 1 }; val hashes=listOf(hash(a),hash(b))
        val request=IecRequest(IecPurpose.PHYSICAL_QUALIFICATION_ATTEMPT,"player","plan",IecCodec.AC3,carrier,attrs,attach,route,4,
            "content","attempt",1000,12288,2,contentUriSha256="b".repeat(64),contentFirstAuSha256=hashes[0],
            contentAuSha256=hashes,selectedProfiles=listOf(row),explicitQualificationAction=true,
            permittedSeekActions=listOf(IecSeekAction(1,100,1,hashes[1])))
        val auth=IecCoreAuthority.issue(EnginePolicy(policy),request,0) { IecLiveFacts(policy,attach,route,4,listOf(row)) }
        val uid=Any(); val admission=IecAdmittedSource("content","b".repeat(64),uid,7)
        val life=IecLifecycle(auth); val binding=bind(life,admission,uid,a,0)
        val fact=IecSourceFacts(IecCodec.AC3,1,hashes[0],"occ",admission,binding,uid,7,"track",1,0,0)
        val bound=requireNotNull(life.bindFirst(fact,1)); assertTrue(life.prepared(bound,fact,1))
        assertTrue(auth.physicalLedger.opened(11,1,1)); assertTrue(life.commitAu(fact))
        assertEquals(2L,life.beginSeek(1,100,2)); assertFalse(life.permitsOutput(1))
        assertTrue(life.acknowledgeBurst(fact,11,1)); assertNull(life.nextBurstTicket())
        assertFalse(life.acknowledgeBurst(fact,11,1))
    }
    @Test fun protectedStreamBindsDistinctInnerAndOuterPeriodNamespaces() {
        val auth=IecCoreAuthority.issue(EnginePolicy(policy),virtual(),0) { IecLiveFacts(policy,null,null,1) }
        val life=IecLifecycle(auth); val inner=Any(); val outer=Any(); val bytes=ByteArray(8)
        val admission=IecAdmittedSource("content","b".repeat(64),inner,7)
        val binding=bind(life,admission,outer,bytes,0)
        assertNotSame(inner,outer); assertSame(binding,life.bindOccurrence(binding.stream,outer,7))
        assertNull(life.bindOccurrence(binding.stream,Any(),7))
        assertNull(life.bindOccurrence(binding.stream,outer,8))
        val fake=object : IecAdmittedSampleStream { override fun iecAdmittedSource()=admission }
        assertNull(life.bindOccurrence(fake,outer,7))
        val fact=IecSourceFacts(IecCodec.AC3,1,hash(bytes),"occ",admission,binding,outer,7,"track",1,0,0)
        val wrongContent=IecAdmittedSource("other","b".repeat(64),inner,7)
        assertNull(life.bindFirst(fact.copy(admission=wrongContent),1))
        val first=requireNotNull(life.bindFirst(fact,1)); assertTrue(life.prepared(first,fact,1))
        val epoch=requireNotNull(life.beginSeek(1,100,2))
        assertNotEquals(binding.generation,epoch)
        assertFalse(first.matches(auth,fact.copy(generation=epoch),3))
    }
}
