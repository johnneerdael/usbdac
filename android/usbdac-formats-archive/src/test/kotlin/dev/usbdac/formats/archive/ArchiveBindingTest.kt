package dev.usbdac.formats.archive

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import dev.usbdac.sourceio.LocalResourceReceipt
import org.junit.Assert.*
import org.junit.Test

@OptIn(UnstableApi::class)
class ArchiveBindingTest {
    private fun request() = WavPackCompanionRequest("source", LocalResourceReceipt("owner", 0, 8, "stable_handle_mutation_checked_seconds"), "attempt")
    private fun now() = System.nanoTime() / 1_000_000
    private val resolver = object : WavPackCompanionResolver {
        override fun resolve(request: WavPackCompanionRequest, completion: (WavPackCompanionResult) -> Unit): WavPackResolution {
            completion(WavPackCompanionResult.Absent); return WavPackResolution { }
        }
    }
    @Test fun reusableSpecificationProducesIndependentPlayerBindings() {
        val specification = ArchiveFormats()
        val first = specification.bindForPlayer(); val second = specification.bindForPlayer()
        assertNotSame(first, second); assertNotSame(first.extension, second.extension)
        first.close(); second.close()
    }
    @Test fun releaseWaitsForActualPeriodRetirementAndFailedConstructionClosesImmediately() {
        val gate = ResolverGate(); val binding = ArchiveBinding(null, null, gate = gate)
        assertTrue(binding.acquire()); binding.close(); assertFalse(binding.acquire())
        assertTrue(gate.await(resolver, request(), { false }, ::now, now() + 2000) is ResolverGate.Outcome.Resolved)
        binding.retired()
        assertEquals(ResolverGate.Outcome.Busy, gate.await(resolver, request(), { false }, ::now, now() + 2000))
        binding.close()
        val failedConstructionGate = ResolverGate(); val unused = ArchiveBinding(null, null, gate = failedConstructionGate)
        unused.close()
        assertEquals(ResolverGate.Outcome.Busy, failedConstructionGate.await(resolver, request(), { false }, ::now, now() + 2000))
    }
}
