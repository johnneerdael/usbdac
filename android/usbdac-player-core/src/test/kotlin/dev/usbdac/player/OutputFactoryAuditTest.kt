package dev.usbdac.player

import dev.usbdac.StreamRequest
import dev.usbdac.media3.OpenedOutput
import dev.usbdac.media3.OutputSource
import org.junit.Assert.*
import org.junit.Test

class OutputFactoryAuditTest {
    private fun target() = object : OutputSource {
        override fun open(request: StreamRequest): OpenedOutput = error("no output")
        override fun close(output: OpenedOutput) = Unit
        override fun takeLookAgain() = false
        override fun setVolumeMultiplier(multiplier: Float) = Unit
    }
    @Test fun physicalFactoryIsBlockedBeforeCreationAndCountedSeparately() {
        val audit = OutputFactoryAudit.silentSuppliedPcm("run", target(), null, "test-composition")
        try { audit.beforeFactory(OutputFactoryAudit.Factory.ANDROID_AUDIO_OUTPUT); fail("expected blocked factory") }
        catch (_: IllegalStateException) { }
        val evidence = audit.snapshot()
        assertEquals(1, evidence.forbiddenAttempts); assertEquals("guarded_before_factory", evidence.physicalCreationEvidence)
        assertEquals(listOf("blocked:ANDROID_AUDIO_OUTPUT"), evidence.events)
    }
    @Test fun unboundSourceCannotClaimCoverage() {
        val source = target(); val audit = OutputFactoryAudit.silentSuppliedPcm("run", source, null, "test-composition")
        try { audit.verifyComposition(target(), null); fail("unbound target") } catch (_: IllegalStateException) { }
        assertFalse(audit.snapshot().compositionVerified)
        audit.verifyComposition(source, null); audit.beforeFactory(OutputFactoryAudit.Factory.SUPPLIED_PCM)
        assertTrue(audit.snapshot().compositionVerified)
    }
}
