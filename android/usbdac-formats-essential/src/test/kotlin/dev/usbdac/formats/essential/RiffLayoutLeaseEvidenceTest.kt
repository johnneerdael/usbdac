package dev.usbdac.formats.essential

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import dev.usbdac.sourceio.LocalResourceReceipt
import dev.usbdac.sourceio.OwnedLocalInputLease
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

@OptIn(UnstableApi::class)
class RiffLayoutLeaseEvidenceTest {
    private class Owner(val bytes: ByteArray) : OwnedLocalInputLease {
        var token = "owner"; var entered: CountDownLatch? = null; var resume: CountDownLatch? = null
        override fun readAt(relative: Long, buffer: ByteArray, offset: Int, count: Int): Int {
            entered?.countDown(); resume?.await(2, TimeUnit.SECONDS)
            val n = minOf(count, bytes.size - relative.toInt()); if (n <= 0) return -1
            bytes.copyInto(buffer, offset, relative.toInt(), relative.toInt() + n); return n
        }
        override fun grantedLength() = bytes.size.toLong()
        override fun validateIdentity() = Unit
        override fun resourceReceipt() = LocalResourceReceipt(token, 0, bytes.size.toLong(), "test")
        override fun cancel() = Unit; override fun isCancelled() = false; override fun close() = Unit
    }
    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
    @Test fun stableSameOwnerRevalidatesAndMutationOrRebindFails() {
        val bytes = ByteArray(128) { it.toByte() }; val original = Owner(bytes.copyOf()); var current: OwnedLocalInputLease? = original
        val proof = RiffLayoutLeaseEvidence({ current }, { false }, bytes.size, digest(bytes), { 0 })
        assertTrue(proof.authorize()); proof.beforeReposition()
        original.bytes[20] = 99
        try { proof.beforeReposition(); fail("changed payload") } catch (_: IOException) { }
        assertFalse(proof.authorize())
        original.bytes[20] = bytes[20]
        val fresh = RiffLayoutLeaseEvidence({ current }, { false }, bytes.size, digest(bytes), { 0 }); assertTrue(fresh.authorize())
        current = Owner(bytes.copyOf())
        try { fresh.beforeReposition(); fail("new owner") } catch (_: IOException) { }
    }
    @Test fun genericRebindRevokesTypedProofButUnarmedStockCanContinue() {
        val proof = RiffLayoutLeaseEvidence({ null }, { false }, 0, digest(ByteArray(0)), { 0 })
        proof.beforeReposition(); proof.beforeReposition(); assertFalse(proof.authorize())
        val armed = RiffLayoutLeaseEvidence({ null }, { false }, 0, digest(ByteArray(0)), { 0 }); assertTrue(armed.authorize())
        try { armed.beforeReposition(); fail("generic rebind") } catch (_: IOException) { }
    }
    @Test fun firstOwnerFailureAndRequestSurviveInvalidation() {
        val proof = RiffLayoutLeaseEvidence({ null }, { false }, 0, digest(ByteArray(0)), { 0 })
        assertTrue(proof.authorize())
        val first = try { proof.beforeReposition(5_184_068, 5_184_068, -1); fail("expected refusal"); null } catch (e: IOException) { e }
        assertNotNull(first)
        assertTrue(first!!.message!!.contains("position=5184068 relative=5184068 length=-1"))
        assertEquals("PCM layout rebind requires same owner", first.cause!!.message)
        val later = try { proof.maybeThrowError(); fail("expected retained refusal"); null } catch (e: IOException) { e }
        assertSame(first, later)
        val retry = try { proof.beforeReposition(9, 9, -1); fail("expected retained refusal"); null } catch (e: IOException) { e }
        assertSame(first, retry)
    }
    @Test fun authorizationNeverWaitsForBlockingOwnerRevalidation() {
        val owner = Owner(ByteArray(16)); owner.entered = CountDownLatch(1); owner.resume = CountDownLatch(1)
        val proof = RiffLayoutLeaseEvidence({ owner }, { false }, 16, digest(owner.bytes), { 0 })
        val worker = Thread { proof.beforeReposition() }.apply { isDaemon = true; start() }
        assertTrue(owner.entered!!.await(1, TimeUnit.SECONDS)); assertFalse(proof.authorize())
        owner.resume!!.countDown(); worker.join(2000); assertFalse(worker.isAlive); assertTrue(proof.authorize())
    }
}
