package dev.usbdac.formats.archive

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import dev.usbdac.sourceio.LocalResourceReceipt
import dev.usbdac.sourceio.OwnedLocalInputLease
import java.io.IOException
import java.security.MessageDigest

/** Private evidence binds expected hashes to the exact two already-open resources. */
@OptIn(UnstableApi::class)
internal class VerifiedWavPackPair private constructor(
    private val attempt: String, private val main: LocalResourceReceipt, private val correction: LocalResourceReceipt,
    mainHash: ByteArray, correctionHash: ByteArray,
) {
    private val expectedMain = mainHash.copyOf()
    private val expectedCorrection = correctionHash.copyOf()
    fun matches(owner: OwnedLocalInputLease, attemptToken: String, expected: ByteArray, correctionRole: Boolean): Boolean {
        owner.validateIdentity()
        val receipt = owner.resourceReceipt()
        return attemptToken == attempt && receipt == (if (correctionRole) correction else main) &&
            MessageDigest.isEqual(if (correctionRole) expectedCorrection else expectedMain, expected)
    }
    companion object {
        fun verify(main: OwnedLocalInputLease, correction: OwnedLocalInputLease, attempt: String,
            mainExpected: ByteArray, correctionExpected: ByteArray, cancelled: () -> Boolean,
            nowMillis: () -> Long, deadline: Long): VerifiedWavPackPair {
            require(attempt.isNotBlank() && attempt.length <= 128 && mainExpected.size == 32 && correctionExpected.size == 32)
            val mainLength = main.grantedLength(); val correctionLength = correction.grantedLength()
            if (mainLength !in 1..268435456 || correctionLength !in 1..268435456 ||
                mainLength > 536870912L - correctionLength) throw WavPackException("association_limit")
            fun hash(owner: OwnedLocalInputLease, length: Long, expected: ByteArray): LocalResourceReceipt {
                owner.validateIdentity(); val before = owner.resourceReceipt(); val md = MessageDigest.getInstance("SHA-256")
                val buffer = ByteArray(65536); var offset = 0L
                while (offset < length) {
                    if (cancelled() || owner.isCancelled()) throw WavPackException("cancelled")
                    if (nowMillis() > deadline) throw WavPackException("association_timeout")
                    val n = owner.readAt(offset, buffer, 0, minOf(buffer.size.toLong(), length - offset).toInt())
                    if (n == C.RESULT_END_OF_INPUT || n <= 0 || n > length - offset) throw WavPackException("source_io")
                    if (cancelled() || owner.isCancelled()) throw WavPackException("cancelled")
                    md.update(buffer, 0, n); offset += n
                }
                owner.validateIdentity()
                if (owner.resourceReceipt() != before) throw WavPackException("source_changed")
                if (!MessageDigest.isEqual(md.digest(), expected)) throw WavPackException("association_mismatch")
                return before
            }
            val mainReceipt = hash(main, mainLength, mainExpected)
            val correctionReceipt = hash(correction, correctionLength, correctionExpected)
            main.validateIdentity(); correction.validateIdentity()
            if (main.resourceReceipt() != mainReceipt || correction.resourceReceipt() != correctionReceipt) throw WavPackException("source_changed")
            return VerifiedWavPackPair(attempt, mainReceipt, correctionReceipt, mainExpected, correctionExpected)
        }
    }
}
