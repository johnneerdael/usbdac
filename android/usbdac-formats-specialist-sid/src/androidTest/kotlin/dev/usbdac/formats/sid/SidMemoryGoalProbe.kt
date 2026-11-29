package dev.usbdac.formats.sid
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.usbdac.sourceio.LocalResourceReceipt
import dev.usbdac.sourceio.OwnedLocalInputLease
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class SidMemoryGoalProbe {
 private class Memory(private val bytes:ByteArray):OwnedLocalInputLease {
  private var stopped=false;private var closed=false
  override fun readAt(relative:Long,buffer:ByteArray,offset:Int,count:Int):Int {if(stopped||closed)return -1;val n=minOf(count,bytes.size-relative.toInt(),1021);if(n<=0)return -1;bytes.copyInto(buffer,offset,relative.toInt(),relative.toInt()+n);return n}
  override fun grantedLength()=bytes.size.toLong()
  override fun validateIdentity(){check(!closed)}
  override fun resourceReceipt()=LocalResourceReceipt("authored-sid-memory",0,bytes.size.toLong(),"immutable")
  override fun cancel(){stopped=true};override fun isCancelled()=stopped;override fun close(){closed=true}
 }
 // Original project-authored control under GPL-3.0-only; no persisted media.
 private fun source():ByteArray {val b=ByteArray(124+0xf3);"PSID".toByteArray().copyInto(b)
  fun w(p:Int,v:Int){b[p]=(v ushr 8).toByte();b[p+1]=v.toByte()}
  w(4,2);w(6,124);w(8,0x1000);w(10,0x1000);w(12,0x1080);w(14,2);w(16,1);w(118,0x24)
  "Original SID Control".toByteArray().copyInto(b,22);"USB DAC Project".toByteArray().copyInto(b,54);"2026 GPL-3.0-only".toByteArray().copyInto(b,86)
  val init=intArrayOf(141,240,16,162,24,169,0,157,0,212,202,16,250,141,241,16,169,8,141,3,212,169,240,141,6,212,169,15,141,24,212,169,69,141,0,212,169,29,141,1,212,173,240,16,240,10,169,138,141,0,212,169,58,141,1,212,169,65,141,4,212,96);val play=intArrayOf(238,241,16,173,241,16,201,25,208,5,169,64,141,4,212,173,241,16,201,50,208,10,169,0,141,241,16,169,65,141,4,212,96);check(init.size<=0x80&&0x80+play.size<=0xf0);init.forEachIndexed { i,x->b[124+i]=x.toByte() };play.forEachIndexed { i,x->b[124+0x80+i]=x.toByte() };return b
 }
 private fun render(s:SidSession,chunk:Int):ShortArray {
  val out=ShortArray(192000);val checkpoints=longArrayOf(9600,33600,57600,81600);val gates=mutableListOf<Int>();var at=0;var checkpoint=0
  while(true) {val block=s.render(chunk)?:break;assertTrue(block.isNotEmpty());val remaining=if(checkpoint<4)(checkpoints[checkpoint]*2-at).toInt() else block.size;val count=minOf(block.size,remaining);for(i in 0 until count step 2)assertEquals(block[i],block[i+1]);block.copyInto(out,at,0,count);at+=count;s.consume(count/2);if(checkpoint<4 && at.toLong()==checkpoints[checkpoint]*2){gates.add(s.registers()[4].toInt() and 1);checkpoint++}}
  assertEquals(out.size,at);assertEquals(listOf(1,0,1,0),gates);return out
 }
 private fun pitch(pcm:ShortArray):Double {var crosses=0;var low=32767;var high=-32768;for(f in 9600 until 16800){val v=pcm[f*2].toInt();low=minOf(low,v);high=maxOf(high,v);if(pcm[(f-1)*2]<=0 && v>0)crosses++};assertTrue(high-low>100);return crosses*48000.0/7200.0}
 @Test fun memoryControl() {val s=SidSession.prepare(Memory(source()),SidPlan(callerAttestsRomIndependent=true));try {
  val info=s.info();assertEquals("101b6f1aed82c1bfb516a3891c89f7511eac4315c380745a9fc0bd5bfd9e95f0",info.sourceSha256);assertEquals(2,info.songs);assertEquals(1,info.installedSids)
  try {s.consume(1);fail("unoffered frames consumed")}catch(_:SidException){}
  assertEquals(2,s.render(1)!!.size);try {s.consume(2);fail("overconsumed")}catch(_:SidException){}
  val first=s.render(63)!!;s.consume(0);assertArrayEquals(first,s.render(63));s.consume(1);assertArrayEquals(first.copyOfRange(2,first.size),s.render(62))
  s.seek(0,2);val one=render(s,257);assertTrue(kotlin.math.abs(pitch(one)-440)<35)
  s.seek(12000,3);val block=s.render(63)!!;assertArrayEquals(one.copyOfRange(24000,24000+block.size),block)
  s.seek(96000,4);assertNull(s.render(1));s.select(2,5);val two=render(s,4096);assertTrue(kotlin.math.abs(pitch(two)-880)<35);assertTrue(kotlin.math.abs(pitch(two)/pitch(one)-2)<0.15)
  s.select(1,6);assertArrayEquals(one,render(s,63))
 } finally {s.close()} }
 @Test fun rejectsStructuralNegatives() {val truncated=source().copyOf(12);try {SidSession.prepare(Memory(truncated),SidPlan(callerAttestsRomIndependent=true));fail("truncated input accepted")}catch(e:SidException){assertTrue(e.message!!.contains("CorruptData"))};val rsid=source();"RSID".toByteArray().copyInto(rsid);try {SidSession.prepare(Memory(rsid),SidPlan(callerAttestsRomIndependent=true));fail("RSID accepted without ROMs")}catch(e:SidException){assertTrue(e.message!!.contains("NeedsAsset"))} }
}
