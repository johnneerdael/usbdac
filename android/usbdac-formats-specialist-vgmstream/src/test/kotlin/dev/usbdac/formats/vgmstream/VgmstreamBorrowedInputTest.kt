package dev.usbdac.formats.vgmstream

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import dev.usbdac.sourceio.LocalResourceReceipt
import dev.usbdac.sourceio.OwnedLocalInputLease
import dev.usbdac.sourceio.SourceChangedException
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@OptIn(UnstableApi::class)
internal class VgmstreamTestRoot(private val data: ByteArray) : OwnedLocalInputLease {
    var token = "stable"; var closes = 0; var cancellations = 0
    override fun resourceReceipt() = LocalResourceReceipt(token, 23, data.size.toLong(), "test")
    override fun grantedLength() = data.size.toLong()
    override fun validateIdentity() = Unit
    override fun isCancelled() = cancellations != 0
    override fun cancel() { cancellations++ }
    override fun close() { closes++ }
    override fun readAt(relative: Long, buffer: ByteArray, offset: Int, count: Int): Int {
        if (relative >= data.size) return -1
        val n = minOf(count, data.size-relative.toInt())
        data.copyInto(buffer,offset,relative.toInt(),relative.toInt()+n)
        return n
    }
}

@OptIn(UnstableApi::class)
class VgmstreamBorrowedInputTest {
    @Test fun retiringBorrowPreservesRootForAnotherDecoder() {
        val root=VgmstreamTestRoot(byteArrayOf(4,5,6)); val receipt=root.resourceReceipt()
        val first=VgmstreamBorrowedInput(root,receipt){false}
        val bytes=ByteArray(2); assertEquals(2,first.readAt(1,bytes,0,2)); assertArrayEquals(byteArrayOf(5,6),bytes)
        first.cancel(); first.close(); assertEquals(0,root.closes); assertEquals(0,root.cancellations)
        val second=VgmstreamBorrowedInput(root,receipt){false}
        assertEquals(2,second.readAt(0,bytes,0,2)); second.close(); assertEquals(0,root.closes)
    }
    @Test fun replacementIsRejectedWithoutClosingRoot() {
        val root=VgmstreamTestRoot(byteArrayOf(1)); val view=VgmstreamBorrowedInput(root,root.resourceReceipt()){false}
        root.token="replacement"
        assertThrows(SourceChangedException::class.java) { view.validateIdentity() }
        view.close(); assertEquals(0,root.closes)
    }
    @Test fun cancelledBlockedBorrowDoesNotCloseOrCancelRoot() {
        val entered=CountDownLatch(1);val release=CountDownLatch(1);val closes=AtomicInteger();val cancels=AtomicInteger()
        val root=object : OwnedLocalInputLease {
            override fun resourceReceipt()=LocalResourceReceipt("blocked",0,1,"test")
            override fun grantedLength()=1L
            override fun validateIdentity()=Unit
            override fun isCancelled()=false
            override fun cancel(){cancels.incrementAndGet()}
            override fun close(){closes.incrementAndGet()}
            override fun readAt(relative: Long,buffer: ByteArray,offset: Int,count: Int): Int {
                entered.countDown();release.await();buffer[offset]=7;return 1
            }
        }
        val view=VgmstreamBorrowedInput(root,root.resourceReceipt()){false}
        val result=java.util.concurrent.atomic.AtomicReference<Throwable?>()
        val thread=Thread { try { view.readAt(0,ByteArray(1),0,1) } catch (failure: Throwable) { result.set(failure) } }
        thread.start();assertTrue(entered.await(2,TimeUnit.SECONDS))
        view.cancel();view.close();assertEquals(0,closes.get());assertEquals(0,cancels.get())
        release.countDown();thread.join(2000);assertFalse(thread.isAlive);assertNotNull(result.get())
    }
}
