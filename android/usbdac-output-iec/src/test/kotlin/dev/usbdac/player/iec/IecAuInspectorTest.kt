package dev.usbdac.player.iec

import dev.usbdac.player.IecCodec
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class IecAuInspectorTest {
    private fun corpus(name: String): ByteArray {
        var dir=File(System.getProperty("user.dir")).absoluteFile
        repeat(6) { val candidate=File(dir,"native/iec/corpus/$name"); if(candidate.isFile) return candidate.readBytes(); dir=dir.parentFile ?: dir }
        error("reference corpus not found")
    }
    private fun occurrence(): SourceOccurrence {
        return testOccurrence("audio")
    }
    private fun inspect(data: ByteArray, codec: IecCodec) = IecAuInspector.inspect(data,codec,0,0,occurrence(),1)
    private fun rejected(data: ByteArray, codec: IecCodec): String = try { inspect(data,codec); fail("Expected refusal"); "" } catch (e:IecInspectionException) { e.reason }
    @Test fun ac3SyncwordMutationNeverBecomesQualified() {
        val data=corpus("ac3-first-au.bin"); inspect(data,IecCodec.AC3)
        data[0]=0; assertEquals("syncword",rejected(data,IecCodec.AC3))
    }
    @Test fun qualifiedBytesAreOwnedAndUnchangedAfterCallerMutation() {
        val data=corpus("ac3-first-au.bin"); val q=inspect(data,IecCodec.AC3); val original=q.copyPayload()
        data[2]=(data[2].toInt() xor 0x7f).toByte(); val copied=q.copyPayload(); assertArrayEquals(original,copied)
        copied[0]=0; assertArrayEquals(original,q.copyPayload())
    }
    @Test fun eac3NonJocAdditionalBitstreamInformationIsStillRefused() {
        val data=corpus("eac3-first-au.bin"); inspect(data,IecCodec.EAC3_BASE)
        // Pinned FFmpeg reference has mixmdate=0, infomdate=0, addbsie at bit 53.
        fun set(bit:Int,value:Int) { val mask=1 shl (7-bit%8); data[bit/8]=if(value==0) (data[bit/8].toInt() and mask.inv()).toByte() else (data[bit/8].toInt() or mask).toByte() }
        set(53,1); for(bit in 54..67) set(bit,0) // one zero-valued additional-info byte, not JOC
        assertEquals("eac3_addbsi_unqualified",rejected(data,IecCodec.EAC3_BASE))
    }
    @Test fun eac3MixMetadataBranchChecksAddbsiAfterAllControlledFields() {
        fun frame(additional: Boolean): ByteArray {
            val data=ByteArray(768); var bit=0
            fun put(value:Int,n:Int) { for(i in n-1 downTo 0) { if((value ushr i) and 1 != 0) data[bit/8]=(data[bit/8].toInt() or (1 shl (7-bit%8))).toByte(); bit++ } }
            put(0x0b77,16); put(0,2); put(0,3); put(383,11); put(0,2); put(3,2); put(2,3); put(0,1); put(16,5)
            put(31,5); put(1,1); put(0x5a,8); put(1,1) // dialnorm, compression and mix metadata
            put(1,1); put(7,6); put(1,1); put(8,6); put(1,2); put(3,5) // scales and mixdef
            put(1,1); repeat(6) { put(if(it==2) 1 else 0,1); if(it==2) put(11,5) } // frame mix config
            put(1,1); put(0,3); put(0,2); put(0,4); put(1,1); put(0,8); put(0,1) // info metadata
            put(if(additional) 1 else 0,1)
            if(additional) { put(0,6); put(0,8) } // non-JOC additional info is still forbidden
            return data
        }
        inspect(frame(false),IecCodec.EAC3_BASE)
        assertEquals("eac3_addbsi_unqualified",rejected(frame(true),IecCodec.EAC3_BASE))
    }
}
