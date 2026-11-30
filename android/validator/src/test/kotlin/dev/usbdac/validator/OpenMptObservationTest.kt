package dev.usbdac.validator

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.MediaSource
import dev.usbdac.media3.*
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

@OptIn(UnstableApi::class)
class OpenMptObservationTest {
    private fun run(left: Float, right: Float, mutateAccepted: Boolean): NativeValidationObserver.EpochSummary {
        val case = ReferenceCorpus.Case("tracker",2,2,File("unused"),"", "", sourceValidBits=32, codec="MOD", container="MOD",
            numericKind=ReferenceCorpus.NumericKind.IEEE_FLOAT32, fidelity="rendered", renderedTracker=true, trackerTitle="ordinary",
            energyWindows=listOf(ReferenceCorpus.EnergyWindow(0,2,ReferenceCorpus.EnergyExpectation.LEFT_DOMINANT)))
        val channel=NativePcmObservationChannel("run"); val base=NativePcmOccurrence("run","occ","queue",MediaSource.MediaPeriodId("uid",2),null,0,0)
        channel.registerOccurrence(base); val occurrence=base.copy(trackId="audio:0"); val observer=NativeValidationObserver(case,channel)
        val descriptor=NativePcmDescriptor("MOD","MOD",32,32,48000,2,null,0,0,"SOURCE","engine_stereo_fl_fr",
            NativePcmNumericKind.IEEE_FLOAT32,null,false,"openmpt-0.8.10-plain",0,"rendered",listOf(1,2),null,
            "OPENMPT",null,"UNKNOWN_OR_ESTIMATE",1_440_000,null,"0.8.10",OpenMptCorpus.SETTINGS,"RECREATE_REPLAY",4,2,"ordinary")
        val key=NativePcmBlockKey(occurrence,0,0,2,32,48000,2,0,1,48000,NativePcmNumericKind.IEEE_FLOAT32,
            null,null,NativePcmSpanKind.RENDERED_ENGINE_SPAN,0,2)
        val bytes=ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).putFloat(left).putFloat(right).putFloat(left).putFloat(right).array()
        try {
            channel.offerSource(base,"preparing","test"); channel.offerDescriptor(occurrence,descriptor)
            assertTrue(channel.reserveRetirement(key)); assertNotNull(channel.offerNormalized(key,ByteBuffer.wrap(bytes)))
            val accepted=bytes.copyOf(); if(mutateAccepted)accepted[0]=(accepted[0].toInt() xor 1).toByte()
            channel.commit(channel.reserveAccepted(key,0,2,8,ByteBuffer.wrap(accepted))!!,2)
            channel.retire(key,2,2,"consumed"); channel.offerEos(occurrence,2)
            val deadline=System.nanoTime()+2_000_000_000L
            while(observer.summary().singleOrNull()?.eos!=true && System.nanoTime()<deadline) Thread.yield()
            return observer.summary().single()
        } finally {
            channel.offerSource(base,"source_retired","closed"); observer.stop()
            val deadline=System.nanoTime()+2_000_000_000L
            while(!observer.isStopped() && System.nanoTime()<deadline) Thread.yield()
            assertTrue(observer.isStopped()); channel.close()
        }
    }
    @Test fun stereoDominanceAndExactAcceptedBitsHaveSeparateVerdicts() {
        val good=run(0.5f,0.05f,false); assertNull(good.energyError); assertFalse(good.handoffMismatch)
        val swapped=run(0.05f,0.5f,false); assertNotNull(swapped.energyError); assertFalse(swapped.handoffMismatch)
        val changed=run(0.5f,0.05f,true); assertNull(changed.energyError); assertTrue(changed.handoffMismatch)
    }
}
