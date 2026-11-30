package dev.usbdac.formats.archive

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import dev.usbdac.sourceio.LocalResourceReceipt
import dev.usbdac.sourceio.OwnedLocalInputLease
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test

@OptIn(UnstableApi::class)
class WavPackAssociationTest {
    private class Owner(private val bytes: ByteArray, var token: String) : OwnedLocalInputLease {
        var closed = false; var cancelled = false
        override fun readAt(relative: Long, buffer: ByteArray, offset: Int, count: Int): Int {
            if (relative == bytes.size.toLong()) return C.RESULT_END_OF_INPUT
            val n = minOf(count, bytes.size - relative.toInt()); bytes.copyInto(buffer, offset, relative.toInt(), relative.toInt() + n); return n
        }
        override fun grantedLength() = bytes.size.toLong()
        override fun validateIdentity() { check(!closed) }
        override fun resourceReceipt() = LocalResourceReceipt(token, 5, bytes.size.toLong(), "stable_handle_mutation_checked_seconds")
        override fun cancel() { cancelled = true }
        override fun isCancelled() = cancelled
        override fun close() { closed = true }
    }
    @Test fun pairReceiptBindsAttemptResourcesAndExpectedHashes() {
        val mainBytes = byteArrayOf(1,2,3,4); val correctionBytes = byteArrayOf(5,6,7)
        val main = Owner(mainBytes, "main"); val correction = Owner(correctionBytes, "wvc")
        val mainHash = MessageDigest.getInstance("SHA-256").digest(mainBytes)
        val correctionHash = MessageDigest.getInstance("SHA-256").digest(correctionBytes)
        val receipt = VerifiedWavPackPair.verify(main, correction, "attempt", mainHash, correctionHash, { false }, { 0L }, 100)
        assertTrue(receipt.matches(main, "attempt", mainHash, false)); assertTrue(receipt.matches(correction, "attempt", correctionHash, true))
        assertFalse(receipt.matches(main, "other", mainHash, false)); assertFalse(receipt.matches(main, "attempt", correctionHash, false))
        correction.token = "replaced"; assertFalse(receipt.matches(correction, "attempt", correctionHash, true))
        assertFalse(main.closed); assertFalse(correction.closed)
    }
    @Test fun wrongHashAndCancellationFailBeforeAnyAssociationReceipt() {
        val main = Owner(byteArrayOf(1), "main"); val correction = Owner(byteArrayOf(2), "wvc")
        val hash = MessageDigest.getInstance("SHA-256").digest(byteArrayOf(1))
        try { VerifiedWavPackPair.verify(main, correction, "attempt", hash, hash, { false }, { 0L }, 100); fail("wrong correction") }
        catch (_: java.io.IOException) { }
        try { VerifiedWavPackPair.verify(main, correction, "attempt", hash, hash, { true }, { 0L }, 100); fail("cancelled") }
        catch (_: java.io.IOException) { }
    }
}
