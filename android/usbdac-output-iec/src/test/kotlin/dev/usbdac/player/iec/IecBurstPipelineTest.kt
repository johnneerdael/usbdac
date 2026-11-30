package dev.usbdac.player.iec

import androidx.media3.exoplayer.audio.AudioOutput
import dev.usbdac.player.IecCodec
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Proxy
import java.nio.ByteBuffer

class IecBurstPipelineTest {
    private class Fake : IecPackerBackend {
        val queue=ArrayDeque<PackedBurst>()
        override fun offer(au: QualifiedAu, canonicalPtsUs: Long): NativePackerStatus {
            queue.add(PackedBurst(ByteArray(8),au.generation,au.sampleIndex+1,au.sampleIndex,au.byteCount.toLong(),canonicalPtsUs)); return NativePackerStatus.ACCEPTED
        }
        override fun poll()=queue.firstOrNull()
        override fun ack(burst: PackedBurst): Boolean { if(queue.firstOrNull()!==burst) return false; queue.removeFirst(); return true }
        override fun outstanding()=OutstandingNative(queue.size,queue.sumOf { it.sourceBytes },queue.sumOf { it.bytes.size.toLong() })
        override fun finish()=if(queue.isEmpty()) NativePackerStatus.DRAINED else NativePackerStatus.PENDING
        override fun close() { queue.clear() }
    }
    private fun occurrence(): SourceOccurrence {
        return testOccurrence("track")
    }
    private fun au(occ: SourceOccurrence,index: Long,pts: Long)=QualifiedAu(IecCodec.AC3,ByteArray(4),"hash",pts,index,occ,1)
    @Test fun failureAndCloseSettlePartialPlusSecondQueuedBurstExactlyOnce() {
        val occ=occurrence(); val first=au(occ,0,0); val backend=Fake(); var writes=0
        val output=Proxy.newProxyInstance(AudioOutput::class.java.classLoader,arrayOf(AudioOutput::class.java)) { _,method,args ->
            if(method.name=="write") { writes++; val buffer=args!![0] as ByteBuffer; if(writes==1) { buffer.position(buffer.position()+4); false } else throw IllegalStateException("dead") }
            else null
        } as AudioOutput
        val pipeline=IecBurstPipeline(backend,IecCodec.AC3,output,1,first)
        assertTrue(pipeline.offer(first)); assertTrue(pipeline.offer(au(occ,1536,32000))); assertFalse(pipeline.pump())
        try { pipeline.pump(); fail("write must fail") } catch (_:IllegalStateException) { }
        assertEquals(4L,pipeline.carrierAcceptedBytes); assertEquals(12L,pipeline.discardedCarrierBytes)
        assertEquals(8L,pipeline.unacknowledgedSourceBytes); assertEquals(2,pipeline.unacknowledgedBursts)
        pipeline.close(); assertEquals(12L,pipeline.discardedCarrierBytes); assertEquals(8L,pipeline.unacknowledgedSourceBytes)
    }
    @Test fun fractionalOrOverlappingPtsIsNotSilentlyRounded() {
        val occ=occurrence(); val first=au(occ,0,0)
        val output=Proxy.newProxyInstance(AudioOutput::class.java.classLoader,arrayOf(AudioOutput::class.java)) { _,_,_->null } as AudioOutput
        val p=IecBurstPipeline(Fake(),IecCodec.AC3,output,1,first); assertTrue(p.offer(first))
        try { p.offer(au(occ,1536,31999)); fail("overlap") } catch (_:IllegalStateException) { }
    }
}
