package dev.usbdac.formats.vgmstream

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import dev.usbdac.sourceio.OwnedLocalInputLease
import dev.usbdac.sourceio.LocalResourceReceipt
import dev.usbdac.sourceio.SourceChangedException

@RunWith(AndroidJUnit4::class)
@OptIn(UnstableApi::class)
class VgmstreamSourceSetGoalProbe {
    private class BlockedLease : OwnedLocalInputLease {
        val entered = CountDownLatch(1); val wake = CountDownLatch(1)
        val cancelled = AtomicBoolean(false); val closes = AtomicInteger()
        override fun grantedLength() = 320L
        override fun resourceReceipt() = LocalResourceReceipt("blocked",0,320,"original")
        override fun validateIdentity() { check(closes.get() == 0) }
        override fun readAt(relative: Long, buffer: ByteArray, offset: Int, count: Int): Int {
            entered.countDown(); wake.await(); return -1
        }
        override fun cancel() { cancelled.set(true); wake.countDown() }
        override fun isCancelled() = cancelled.get()
        override fun close() { check(closes.incrementAndGet() == 1) }
    }
    @Test(timeout = 15000) fun cancelledBlockedOpenRetiresExactlyOnce() {
        val owner = BlockedLease()
        val h = VgmstreamNativeInput.nativeCreate(arrayOf(VgmstreamNativeIo(owner)),arrayOf("main.brstm"),longArrayOf(0),longArrayOf(320),1)
        assertTrue(h != 0L)
        val result = AtomicInteger(-1)
        val worker = Thread { result.set(VgmstreamNativeInput.nativeOpen(h,"main.brstm",0,1.0,0.0,0.0,1)) }
        worker.start(); assertTrue(owner.entered.await(5,TimeUnit.SECONDS))
        VgmstreamNativeInput.nativeCancel(h)
        worker.join(5000); assertFalse(worker.isAlive); assertEquals(6,result.get())
        VgmstreamNativeInput.nativeClose(h); assertEquals(1,owner.closes.get())
    }
    @Test fun escapeAndCaseCollisionFailAndRelease() {
        /* This validates the terminal classifier; the authored decoders do not induce no-progress. */
        assertEquals(-4,VgmstreamDebugBridge.bufferStatus(0,0,4,false))
        assertEquals(0,VgmstreamDebugBridge.bufferStatus(0,0,4,true))
        for (names in listOf(arrayOf("../bad.brstm"), arrayOf("x/a", "x/A"), arrayOf("main.adxkey"),arrayOf(".txtm"))) {
            val owners=names.mapIndexed { i, _ -> OriginalLease(byteArrayOf(1,2,3),"negative$i") }
            val h=VgmstreamNativeInput.nativeCreate(owners.map { VgmstreamNativeIo(it) }.toTypedArray(),names,
                LongArray(names.size),LongArray(names.size){3},1)
            assertEquals(0L,h); assertTrue(owners.all { it.closed.get() })
        }
    }
    @Test fun sourceChangeIsTypedAndRetired() {
        val closes = AtomicInteger()
        val owner = object : OwnedLocalInputLease {
            override fun grantedLength() = 64L
            override fun resourceReceipt() = LocalResourceReceipt("changed",0,64,"original")
            override fun validateIdentity() { throw SourceChangedException("replaced") }
            override fun readAt(relative: Long, buffer: ByteArray, offset: Int, count: Int) = -1
            override fun cancel() = Unit
            override fun isCancelled() = false
            override fun close() { closes.incrementAndGet() }
        }
        val failure = org.junit.Assert.assertThrows(VgmstreamException::class.java) {
            VgmstreamSession.prepare(listOf(VgmstreamMember("changed.brstm",owner,0,64)),"changed.brstm")
        }
        assertEquals("source_changed",failure.code);assertEquals(1,closes.get())
    }
    @Test fun attemptLimitIsBounded() {
        val owner=OriginalLease(byteArrayOf(1,2,3),"attempts")
        val h=VgmstreamNativeInput.nativeCreate(arrayOf(VgmstreamNativeIo(owner)),arrayOf("root/main"),longArrayOf(0),longArrayOf(3),1)
        assertTrue(h != 0L)
        repeat(4097) { assertEquals(0L,VgmstreamDebugBridge.hold(h,"root/main","missing")) }
        val stats=VgmstreamDebugBridge.stats(h)!!
        assertEquals(4096L,stats[0]);assertEquals(4096L,stats[1]);assertTrue(stats[2]>=1)
        assertEquals(0,VgmstreamNativeInput.nativeClose(h));assertTrue(owner.closed.get())
    }
    @Test(timeout = 15000) fun retirementFailureIsIsolatedToItsOwner() {
        val a = OriginalLease(byteArrayOf(1,2,3),"failed-owner")
        val entered = CountDownLatch(1); val finish = CountDownLatch(1); val closed = AtomicBoolean()
        val b = object : OwnedLocalInputLease {
            override fun grantedLength() = 3L
            override fun resourceReceipt() = LocalResourceReceipt("healthy-owner",0,3,"original")
            override fun validateIdentity() = Unit
            override fun readAt(relative: Long, buffer: ByteArray, offset: Int, count: Int) = -1
            override fun cancel() = Unit
            override fun isCancelled() = false
            override fun close() { entered.countDown(); finish.await(); closed.set(true) }
        }
        fun create(owner: OwnedLocalInputLease): Long = VgmstreamNativeInput.nativeCreate(
            arrayOf(VgmstreamNativeIo(owner)),arrayOf("main"),longArrayOf(0),longArrayOf(3),1)
        val first = create(a); val second = create(b)
        assertTrue(first != 0L && second != 0L)
        val healthy = FutureTask { VgmstreamNativeInput.nativeClose(second) }
        Thread(healthy).start()
        try {
            assertTrue(entered.await(5,TimeUnit.SECONDS))
            assertTrue(VgmstreamDebugBridge.injectRetirementFailure(first))
            assertEquals(-1,VgmstreamNativeInput.nativeClose(first))
        } finally { finish.countDown() }
        assertEquals(0,healthy.get(5,TimeUnit.SECONDS).toInt())
        assertTrue(a.closed.get()); assertTrue(closed.get())
    }
    @Test fun fatalReadThrowableIsPreservedAndOwnerRetires() {
        val closes = AtomicInteger()
        val owner = object : OwnedLocalInputLease {
            override fun grantedLength() = 64L
            override fun resourceReceipt() = LocalResourceReceipt("fatal",0,64,"original")
            override fun validateIdentity() = Unit
            override fun readAt(relative: Long, buffer: ByteArray, offset: Int, count: Int): Int = throw AssertionError("fatal-read")
            override fun cancel() = Unit
            override fun isCancelled() = false
            override fun close() { closes.incrementAndGet() }
        }
        val failure = org.junit.Assert.assertThrows(VgmstreamException::class.java) {
            VgmstreamSession.prepare(listOf(VgmstreamMember("fatal.brstm",owner,0,64)),"fatal.brstm")
        }
        assertTrue(failure.cause is AssertionError); assertEquals(1,closes.get())
    }
    @Test(timeout = 15000) fun mainSubrangeAndExplicitSiblingRetire() {
        val bytes = ByteArray(0x150)
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        val base = 0x10
        "RSTM".toByteArray().copyInto(bytes, base)
        b.putShort(base+4, 0xfeff.toShort()); b.putShort(base+6, 1); b.putInt(base+8,0x140); b.putShort(base+12,0x40)
        "HEAD".toByteArray().copyInto(bytes,base+0x40)
        b.put(base+0x48,1);b.put(base+0x49,1);b.put(base+0x4a,2);b.putShort(base+0x4c,32000)
        b.putInt(base+0x50,4);b.putInt(base+0x54,16);b.putInt(base+0x58,0x100);b.putInt(base+0x60,32);b.putInt(base+0x70,32)
        repeat(16){b.putShort(base+0x100+it*2,(100+it).toShort());b.putShort(base+0x120+it*2,(-200-it).toShort())}
        val main = OriginalLease(bytes,"main",4096)
        val sibling = OriginalLease(byteArrayOf(7,6,5,4,3,2),"sibling",8192)
        val session = VgmstreamSession.prepare(listOf(VgmstreamMember("dir/main.brstm",main,base.toLong(),0x140),
            VgmstreamMember("dir/sibling.bin",sibling,1,4)),"dir/main.brstm")
        assertEquals(2,session.info().channels)
        assertEquals(4096L,session.info().sources[0].grantOffset)
        assertEquals(base.toLong(),session.info().sources[0].memberOffset)
        val old = session.render(3); assertEquals(3,old.frames)
        session.reset()
        val stale = org.junit.Assert.assertThrows(VgmstreamException::class.java) { session.commit(old) {} }
        assertEquals("cancelled",stale.code)
        session.close()
        assertTrue(main.closed.get());assertTrue(sibling.closed.get())

        val main2 = OriginalLease(bytes,"main2")
        val sibling2 = OriginalLease(byteArrayOf(7,6,5,4,3,2),"sibling2")
        val h = VgmstreamNativeInput.nativeCreate(arrayOf(VgmstreamNativeIo(main2),VgmstreamNativeIo(sibling2)),
            arrayOf("dir/main.brstm","dir/sibling.bin"),longArrayOf(base.toLong(),1),longArrayOf(0x140,4),3)
        assertTrue(h != 0L)
        assertEquals(0,VgmstreamNativeInput.nativeOpen(h,"dir/main.brstm",0,1.0,0.0,0.0,1))
        assertEquals(0L,VgmstreamDebugBridge.hold(h,"dir/main.brstm","../../escape"))
        assertEquals(0L,VgmstreamDebugBridge.hold(h,"dir/main.brstm","missing.fev"))
        assertEquals(0L,VgmstreamDebugBridge.hold(h,"dir/main.brstm","main.adxkey"))
        assertEquals(0L,VgmstreamDebugBridge.hold(h,"dir/main.brstm",".txtm"))
        val held = ArrayList<Long>()
        repeat(16) { val id=VgmstreamDebugBridge.hold(h,"dir/main.brstm","sibling.bin"); if(id!=0L) held.add(id) }
        assertTrue(held.isNotEmpty() && held.size < 16)
        held.forEach { VgmstreamDebugBridge.release(it) }
        val child = VgmstreamDebugBridge.hold(h,"dir/main.brstm","sibling.bin")
        assertTrue(child != 0L)
        val reopen = VgmstreamDebugBridge.hold(h,"dir/sibling.bin","sibling.bin")
        assertTrue(reopen != 0L)
        val reopenedBytes = ByteArray(2)
        assertEquals(2,VgmstreamDebugBridge.read(reopen,0,reopenedBytes))
        assertArrayEquals(byteArrayOf(6,5),reopenedBytes)
        VgmstreamDebugBridge.release(reopen)
        val closeFuture = FutureTask { VgmstreamNativeInput.nativeClose(h) }
        val closer = Thread(closeFuture)
        closer.start()
        try {
            assertTrue(VgmstreamDebugBridge.awaitRetiring(child))
            assertTrue(closer.isAlive); assertFalse(main2.closed.get()); assertFalse(sibling2.closed.get())
            org.junit.Assert.assertThrows(TimeoutException::class.java) { closeFuture.get(25,TimeUnit.MILLISECONDS) }
            val out = ByteArray(8)
            assertEquals(3,VgmstreamDebugBridge.read(child,1,out))
            assertArrayEquals(byteArrayOf(5,4,3),out.copyOf(3))
        } finally { VgmstreamDebugBridge.release(child) }
        assertEquals(0,closeFuture.get(5,TimeUnit.SECONDS).toInt()); closer.join(5000); assertFalse(closer.isAlive)
        assertTrue(main2.closed.get()); assertTrue(sibling2.closed.get())
    }
}
