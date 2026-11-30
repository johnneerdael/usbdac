package dev.usbdac.formats.gme

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.usbdac.sourceio.LocalResourceReceipt
import dev.usbdac.sourceio.OwnedLocalInputLease
import java.io.ByteArrayOutputStream
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class GmeNsfMemoryGoalProbe {
    private class Memory(private val bytes: ByteArray) : OwnedLocalInputLease {
        private var cancelled=false
        var closed=false
        override fun readAt(relative: Long, buffer: ByteArray, offset: Int, count: Int): Int {
            if(cancelled||closed||relative !in 0L until bytes.size.toLong())return -1
            val n=minOf(count,bytes.size-relative.toInt());bytes.copyInto(buffer,offset,relative.toInt(),relative.toInt()+n);return n
        }
        override fun grantedLength()=bytes.size.toLong()
        override fun validateIdentity(){check(!closed)}
        override fun resourceReceipt()=LocalResourceReceipt("original-nsf-control",0,bytes.size.toLong(),"immutable")
        override fun cancel(){cancelled=true}
        override fun isCancelled()=cancelled
        override fun close(){closed=true}
    }
    private fun program():ByteArray {
        val code=ByteArray(0x120){0xea.toByte()}
        val init=intArrayOf(0xaa,0xa9,0,0x85,0,0xa9,1,0x8d,0x15,0x40,0xa9,0xbf,0x8d,0,0x40,0x8a,0xf0,4,0xa9,0x7e,0xd0,2,0xa9,0xfd,0x8d,2,0x40,0xa9,0,0x8d,3,0x40,0x60)
        val play=intArrayOf(0xe6,0,0xa5,0,0xc9,30,0xd0,6,0xa9,0xb0,0x8d,0,0x40,0x60,0xc9,45,0xd0,5,0xa9,0xbf,0x8d,0,0x40,0x60)
        init.forEachIndexed { i,v -> code[i]=v.toByte() };play.forEachIndexed { i,v -> code[0x100+i]=v.toByte() }
        assertEquals(0xfd,code[0x17].toInt() and 255);assertEquals(30,code[0x105].toInt());assertEquals(45,code[0x10f].toInt())
        return code
    }
    private fun nsf():ByteArray {
        val header=ByteArray(128);"NESM\u001a".toByteArray(Charsets.US_ASCII).copyInto(header)
        header[5]=1;header[6]=2;header[7]=2;header[9]=0x80.toByte();header[11]=0x80.toByte();header[12]=0;header[13]=0x81.toByte()
        "Original goal".toByteArray().copyInto(header,14);header[0x6e]=0x1a;header[0x6f]=0x41
        return header+program()
    }
    private fun nsfe(playlist:ByteArray, authFields:Int = 2):ByteArray {
        val out=ByteArrayOutputStream();out.write("NSFE".toByteArray())
        fun put32(v:Int){repeat(4){out.write(v ushr (8*it) and 255)}}
        fun chunk(tag:String,data:ByteArray){put32(data.size);out.write(tag.toByteArray());out.write(data)}
        chunk("INFO",byteArrayOf(0,0x80.toByte(),0,0x80.toByte(),0,0x81.toByte(),0,0,2,1));chunk("DATA",program())
        chunk("time",byteArrayOf(0xb0.toByte(),4,0,0,0x40,6,0,0));chunk("tlbl","Low\u0000High\u0000".toByteArray())
        if(authFields>0)chunk("auth",listOf("Goal","Author","Rights","Dumper").take(authFields).joinToString("\u0000",postfix="\u0000").toByteArray())
        chunk("plst",playlist);chunk("NEND",byteArrayOf())
        return out.toByteArray()
    }
    private fun render(s:GmeSession,track:Int,epoch:Long,chunk:Int):ShortArray {
        s.select(track,epoch);val out=ShortArray(192000);var at=0
        while(true){val block=s.render(chunk)?:break;block.copyInto(out,at);at+=block.size;s.consume(block.size/2)}
        assertEquals(out.size,at);return out
    }
    private fun oracle(samples:ShortArray,timer:Int) {
        fun energy(a:Int,b:Int):Long {var total=0L;for(i in a until b)total+=kotlin.math.abs(samples[i*2].toInt());return total/(b-a)}
        assertTrue(energy(4800,16800)>50);assertTrue(energy(28800,32640)*4<energy(4800,16800));assertTrue(energy(48000,72000)>50)
        var last=0;var crossings=0;for(i in 48000 until 72000){val v=samples[i*2].toInt();if((last<0&&v>=0)||(last>=0&&v<0))crossings++;last=v}
        val expected=1789772.72727/(16*(timer+1));assertTrue("frequency $crossings expected $expected",kotlin.math.abs(crossings-expected)<=expected*0.02)
    }
    @Test fun logicalRemapsAndSourceMetadataAreIndependent() {
        val a=GmeSession.prepare(Memory(nsf()),GmePlan(96000))
        try {
            val b=GmeSession.prepare(Memory(nsfe(byteArrayOf(1,0,1))),GmePlan(96000))
            try {
            val table=b.programs();assertEquals(GmeSourceProfile.NSFE_NTSC_APU,table.profile);assertEquals(3,table.logicalCount);assertEquals(2,table.physicalCount)
            val first=b.program(0);val duplicate=b.program(2);assertEquals(1,first.physical);assertEquals(1,duplicate.physical);assertNotEquals(first.stableId,duplicate.stableId)
            assertEquals("High",first.sourceLabel);assertEquals(1600,first.sourceTimeMs)
            val low=render(a,0,1,4096);val high=render(a,1,2,257);oracle(low,253);oracle(high,126)
            assertArrayEquals(high,render(b,0,1,257));assertArrayEquals(low,render(b,1,2,63));assertArrayEquals(high,render(b,2,3,4096))
            assertEquals("High",b.info().song);assertEquals(1600,b.info().lengthMs)
            b.seek(10001,4);assertArrayEquals(high.copyOfRange(20002,20002+126),b.render(63));b.consume(0)
            assertTrue(runCatching { b.select(3,5) }.isFailure);assertEquals(2,b.selectedProgramInfo().logical)
            val reverse=GmeSession.prepare(Memory(nsfe(byteArrayOf(1,0))),GmePlan(96000))
            try { assertArrayEquals(high,render(reverse,0,1,257));assertArrayEquals(low,render(reverse,1,2,63)) }
            finally { reverse.close() }
            } finally { b.close() }
        } finally { a.close() }
    }
    @Test fun partialAuthFieldsAreSourceBoundedAndAbsentFieldsStayEmpty() {
        val expected=listOf("Goal","Author","Rights","Dumper")
        for (count in 0..4) {
            val memory=Memory(nsfe(byteArrayOf(1,0),count))
            val session=GmeSession.prepare(memory,GmePlan(96000))
            try {
                session.select(0,1)
                var info=session.info()
                var fields=listOf(info.game,info.author,info.copyright,info.dumper)
                assertEquals(expected.take(count)+List(4-count){""},fields)
                session.seek(1,2);info=session.info()
                fields=listOf(info.game,info.author,info.copyright,info.dumper)
                assertEquals(expected.take(count)+List(4-count){""},fields)
                assertEquals(expected.take(count),session.programs().sourceAuth)
            } finally {session.close();assertTrue(memory.closed)}
        }
    }
}
