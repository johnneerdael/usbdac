package dev.usbdac.formats.vgmstream

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.usbdac.sourceio.LocalResourceReceipt
import dev.usbdac.sourceio.OwnedLocalInputLease
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

@OptIn(UnstableApi::class)
internal class OriginalLease(private val bytes: ByteArray, private val name: String, private val grantBase: Long = 0) : OwnedLocalInputLease {
    private val cancelled = AtomicBoolean(false)
    val closed = AtomicBoolean(false)
    override fun grantedLength() = bytes.size.toLong()
    override fun resourceReceipt() = LocalResourceReceipt(name, grantBase, bytes.size.toLong(), "original")
    override fun validateIdentity() { check(!closed.get()) }
    override fun readAt(relative: Long, buffer: ByteArray, offset: Int, count: Int): Int {
        if (cancelled.get() || relative < 0 || relative >= bytes.size) return -1
        val n = minOf(count, 7, bytes.size - relative.toInt())
        bytes.copyInto(buffer, offset, relative.toInt(), relative.toInt() + n)
        return n
    }
    override fun cancel() { cancelled.set(true) }
    override fun isCancelled() = cancelled.get()
    override fun close() { check(closed.compareAndSet(false, true)) }
}
@RunWith(AndroidJUnit4::class)
class VgmstreamMemoryGoalProbe {
    private fun bytes(size: Int, big: Boolean = true) = ByteBuffer.allocate(size).order(if (big) ByteOrder.BIG_ENDIAN else ByteOrder.LITTLE_ENDIAN)
    private fun text(b: ByteBuffer, off: Int, s: String) { s.toByteArray(Charsets.US_ASCII).forEachIndexed { i, x -> b.put(off+i,x) } }
    private fun p16(b: ByteBuffer, off: Int, v: Int) { b.putShort(off, v.toShort()) }
    private fun brstm(): ByteArray {
        val b = bytes(0x140); text(b,0,"RSTM"); p16(b,4,0xfeff);p16(b,6,1);b.putInt(8,b.capacity());p16(b,12,0x40);text(b,0x40,"HEAD")
        b.put(0x48,1);b.put(0x49,1);b.put(0x4a,2);p16(b,0x4c,32000);b.putInt(0x50,4);b.putInt(0x54,16);b.putInt(0x58,0x100);b.putInt(0x60,32);b.putInt(0x70,32)
        repeat(16) { p16(b,0x100+2*it,100+it);p16(b,0x120+2*it,-200-it) }; return b.array()
    }
    private fun nintendo(bcstm: Boolean, big: Boolean): ByteArray {
        val b=bytes(0x140,big);text(b,0,if(bcstm)"CSTM" else "FSTM");p16(b,4,0xfeff);p16(b,6,0x40);b.putInt(8,0x400);b.putInt(12,b.capacity());p16(b,0x10,2)
        p16(b,0x14,0x4000);b.putInt(0x18,0x40);b.putInt(0x1c,0x80);p16(b,0x20,0x4002);b.putInt(0x24,0xe0);b.putInt(0x28,0x60)
        text(b,0x40,"INFO");b.put(0x60,1);b.put(0x61,1);b.put(0x62,2);b.putInt(0x64,32000);b.putInt(0x68,4);b.putInt(0x6c,16);b.putInt(0x74,20);b.putInt(0x84,12);text(b,0xe0,"DATA")
        repeat(16){i->val l=if(i<10)0x100+2*i else 0x128+2*(i-10);val r=if(i<10)0x114+2*i else 0x134+2*(i-10);p16(b,l,100+i);p16(b,r,-200-i)};return b.array()
    }
    private fun wem(big: Boolean): ByteArray {
        val b=bytes(108,big);text(b,0,if(big)"RIFX" else "RIFF");b.putInt(4,100);text(b,8,"WAVEfmt ");b.putInt(16,16);p16(b,20,1);p16(b,22,2);b.putInt(24,32000);b.putInt(28,128000);p16(b,32,4);p16(b,34,16);text(b,36,"data");b.putInt(40,64)
        repeat(16){p16(b,44+4*it,100+it);p16(b,46+4*it,-200-it)};return b.array()
    }
    private fun fsb(): ByteArray {
        val b=bytes(0xb0,false);text(b,0,"FSB2");b.putInt(4,2);b.putInt(8,0x80);b.putInt(12,0x20)
        repeat(2){p->val h=0x10+0x40*p;p16(b,h,0x40);b.putInt(h+0x20,8);b.putInt(h+0x24,16);b.putInt(h+0x30,0x111);b.putInt(h+0x34,if(p==0)32000 else 22050);p16(b,h+0x3e,1);repeat(8){i->p16(b,0x90+p*16+i*2,if(p==0)100+i else -200-i)}};return b.array()
    }
    private fun adx(type: Int): ByteArray {
        val b=bytes(0x32);p16(b,0,0x8000);p16(b,2,0x1c);b.put(4,type.toByte());b.put(5,0x12);b.put(6,4);b.put(7,1);b.putInt(8,32000);b.putInt(12,17);p16(b,16,500);p16(b,18,0x300);text(b,0x1a,"(c)CRI");p16(b,0x20,3);repeat(16){b.put(0x22+it,0x78)};return b.array()
    }
    private fun verify(name: String, data: ByteArray, expected: ShortArray, channels: Int, rate: Int, profile: Int, program: Int = 0) {
        val owner=OriginalLease(data,name)
        VgmstreamSession.prepare(listOf(VgmstreamMember(name,owner,0,data.size.toLong())),name,program).use { session ->
            val info=session.info();assertEquals(profile,info.profile);assertEquals(1,info.sampleFormat)
            assertEquals(channels,info.channels);assertEquals(rate,info.sampleRate);assertEquals(2,info.sampleSize)
            val all=ArrayList<Short>(); var done=false
            while(!done){val block=session.render(3);val buffer=ByteBuffer.wrap(block.bytes).order(ByteOrder.nativeOrder());while(buffer.hasRemaining())all.add(buffer.short);done=block.done;assertTrue(all.size<=expected.size)}
            assertArrayEquals(expected, all.toShortArray()); assertTrue(session.render(3).done)
            val midpoint = expected.size / channels / 2
            assertEquals(midpoint.toLong(),session.seek(midpoint.toLong()))
            val middle = ByteBuffer.wrap(session.render(1).bytes).order(ByteOrder.nativeOrder())
            repeat(channels) { ch -> assertEquals(expected[midpoint*channels+ch],middle.short) }
            assertEquals(info.playFrames,session.seek(info.playFrames+100))
            assertEquals(0L,session.seek(0));session.reset()
        }
        assertTrue(owner.closed.get())
    }
    @Test fun originalNineClearProfiles() {
        val stereo=ShortArray(32){i->if(i%2==0)(100+i/2).toShort() else (-200-i/2).toShort()}
        verify("a.brstm",brstm(),stereo,2,32000,1)
        verify("a.bcstm",nintendo(true,false),stereo,2,32000,3)
        verify("a.bfstm",nintendo(false,false),stereo,2,32000,4);verify("a.bfstm",nintendo(false,true),stereo,2,32000,5)
        verify("a.wem",wem(false),stereo,2,32000,6);verify("a.wem",wem(true),stereo,2,32000,7)
        verify("a.fsb",fsb(),ShortArray(8){(-200-it).toShort()},1,22050,2,2)
        verify("a.adx",adx(2),ShortArray(17){if(it%2==0)28 else -32},1,32000,8)
        verify("a.adx",adx(3),shortArrayOf(28,16,34,14,26,1,9,-18,-10,-37,-29,-55,-46,-71,-61,-85,-74),1,32000,9)
    }
    @Test fun encryptedAndUnknownAreDeniedBeforeDecode() {
        val encrypted = adx(3).also { it[0x12] = 4; it[0x13] = 8 }
        val hca = ByteArray(32).also { "HCA\u0000".toByteArray().copyInto(it) }
        val truncated = ByteArray(16).also { "RSTM".toByteArray().copyInto(it) }
        for ((name,data,code) in listOf(Triple("x.adx",encrypted,"open_9"),Triple("x.hca",hca,"open_2"),
            Triple("truncated.brstm",truncated,"open_8"))) {
            val lease = OriginalLease(data,name)
            val error = org.junit.Assert.assertThrows(VgmstreamException::class.java) {
                VgmstreamSession.prepare(listOf(VgmstreamMember(name,lease,0,data.size.toLong())),name)
            }
            assertEquals(code,error.code); assertTrue(lease.closed.get())
        }
    }
    @Test fun fsbProgramSelectionFadeAndOutro() {
        val data=fsb(); val b=ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(0x10+0x28,2); b.putInt(0x10+0x2c,5); b.putInt(0x10+0x30,0x112)
        val lease=OriginalLease(data,"loop.fsb")
        VgmstreamSession.prepare(listOf(VgmstreamMember("loop.fsb",lease,0,data.size.toLong())),"loop.fsb",2).use { session ->
            assertEquals(22050,session.info().sampleRate); session.select(1); assertEquals(32000,session.info().sampleRate)
        }
        val outro=OriginalLease(data,"outro.fsb")
        VgmstreamSession.prepare(listOf(VgmstreamMember("outro.fsb",outro,0,data.size.toLong())),"outro.fsb",1,
            VgmstreamPlan(loops=2.0,ignoreLoop=false,ignoreFade=true)).use { session ->
            val values=ArrayList<Short>(); var done=false
            while(!done) { val block=session.render(1); if(block.bytes.isNotEmpty())values.add(ByteBuffer.wrap(block.bytes).order(ByteOrder.nativeOrder()).short);done=block.done;assertTrue(values.size<=12) }
            assertArrayEquals(shortArrayOf(100,101,102,103,104,105,102,103,104,105,106,107),values.toShortArray())
        }
        val fade=OriginalLease(data,"fade.fsb")
        VgmstreamSession.prepare(listOf(VgmstreamMember("fade.fsb",fade,0,data.size.toLong())),"fade.fsb",1,
            VgmstreamPlan(loops=2.0,fade=4.0/32000.0,ignoreLoop=false)).use { session ->
            val values=ArrayList<Short>();var done=false
            while(!done){val block=session.render(1);if(block.bytes.isNotEmpty())values.add(ByteBuffer.wrap(block.bytes).order(ByteOrder.nativeOrder()).short);done=block.done;assertTrue(values.size<=14)}
            assertEquals(14,values.size);assertTrue(values[10]>values[13]);assertTrue(values[13]>=0)
        }
    }
}
