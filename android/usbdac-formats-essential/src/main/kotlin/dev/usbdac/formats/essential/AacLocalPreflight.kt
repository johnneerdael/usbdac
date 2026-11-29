package dev.usbdac.formats.essential

import dev.usbdac.sourceio.OwnedLocalInputLease
import java.io.IOException

/** A private preflight bound to one already-authorized positional lease; never opens a pathname. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class AacLocalPreflight(private val owner: OwnedLocalInputLease, private val nowMillis: () -> Long,
    private val cancelled: () -> Boolean, private val deadlineMillis: Long) {
    private val receipt = owner.resourceReceipt()
    private fun active() {
        if (cancelled() || owner.isCancelled()) throw IOException("AAC preflight cancelled")
        owner.validateIdentity()
        if (owner.resourceReceipt() != receipt) throw SourceChangedException("AAC source owner changed")
    }
    private val cursor = ContainerHeaderCursor(owner.grantedLength(), owner::readAt, ::active, nowMillis, deadlineMillis)
    private var admitted: AacLedger? = null
    private var committed = false
    @Synchronized fun inspectAdts(): AacAdmissionResult = checked { AacAdtsAdmission.inspect(cursor) }
    @Synchronized fun inspectMov(): AacAdmissionResult = checked { AacMovAdmission.inspect(cursor) }
    private fun checked(scan: () -> AacAdmissionResult): AacAdmissionResult {
        check(admitted == null && !committed)
        active()
        val result = scan()
        active()
        if (result is AacAdmissionResult.Qualified) admitted = result.ledger
        else { cursor.verifyRawEvidence(deadlineMillis, admission = true); active() }
        return result
    }
    /** Single transfer of the already-open owner. The caller retains responsibility for closing it. */
    @Synchronized fun commit(ledger: AacLedger): AacIndexedInput {
        check(!committed && ledger === admitted)
        active(); cursor.verifyRawEvidence(deadlineMillis, admission = true); active()
        committed = true
        return AacIndexedInput(owner, ledger, ::active) { cursor.verifyRawEvidence() }
    }
}
