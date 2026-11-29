package dev.usbdac.formats.archive.dsd

import dev.usbdac.*
import dev.usbdac.media3.DsdStreamDescriptor
import kotlinx.coroutines.flow.first

/** Explicit exact attachment and preservation choice; never creates a fallback player. */
class DsdTransportPlan(val selector: OutputSelector, val dac: DacDeviceInfo,
    val policy: DsdPlaybackPolicy, val sourceSelection: DsdSourceSelection = DsdSourceSelection(), val revision: Long = 0) {
    init { require(revision >= 0); require(policy !is DsdPlaybackPolicy.ConvertPcm) { "Use the explicit PCM compatibility binding for conversion" } }
}

internal class DsdBoundOpenFailure(cause: Throwable, val cleanup: PlayerOpenCleanup) : Exception("bound DSD open failed", cause)

/** The selected output owns its stream, session and framing adapter. */
internal class DsdOutputController(private val plan: DsdTransportPlan,
    private val binding: dev.usbdac.player.PlayerDsdRolloverBinding? = null, private val activationToken: Any? = null) {
    fun open(info: DsdStreamDescriptor, firstBit: Long): Pair<SelectedOutput, SelectedDsdLayout> {
        if (firstBit < 0 || firstBit > info.validBitsPerChannel || firstBit % 8 != 0L || info.validBitsPerChannel % 8 != 0L)
            throw DsdSourceFailure("dsd_transport_partial_byte")
        val selector = if (binding != null) try {
            binding.beforeOpen(plan, plan.selector, plan.dac, plan.revision, checkNotNull(activationToken))
        } catch (failure: Throwable) { throw DsdBoundOpenFailure(failure, PlayerOpenCleanup.NoResources) } else plan.selector
        var refusal: Throwable? = null
        var allTargetsExhausted = false
        try {
        for (target in plan.policy.targets()) {
            if (target == DsdTarget.PCM) throw DsdSourceFailure("pcm_fallback_forbidden")
            val remainingBits = info.validBitsPerChannel - firstBit
            if (target == DsdTarget.DOP && remainingBits % 16 != 0L) {
                refusal = DsdSourceFailure("dsd_transport_partial_dop_pair")
                continue
            }
            val originalScope = binding?.originalOpenScope(checkNotNull(activationToken))
            val prepared = if (originalScope != null) selector.preparePlayerUsb(plan.dac, originalScope) else selector.prepareUsb(plan.dac)
            var selected: SelectedOutput? = null
            try {
                val request = if (target == DsdTarget.NATIVE) StreamRequest.dsdNative(info.bitRateHz, info.positions.size)
                    else StreamRequest.dop(info.bitRateHz, info.positions.size)
                val kind = if (target == DsdTarget.NATIVE) DsdTargetEncoding.NATIVE else DsdTargetEncoding.DOP
                val result = selector.openDsd(request, setOf(kind), info.positions, if (kind == DsdTargetEncoding.DOP) prepared else null, remainingBits)
                selected = result.first
                binding?.adoptOpened(result.first, result.second, checkNotNull(activationToken))
                return result
            } catch (failure: Throwable) {
                try { if (selected != null) selected.close() else prepared.close() }
                catch (close: Throwable) { failure.addSuppressed(close); throw OutputRetirementException("DSD preparation retirement failed", failure) }
                selected?.session?.let { failure.addSuppressed(UsbHostSessionHandBack.forSession(it)) }
                if (failure !is DsdPreOpenUnsupportedException) throw failure
                if (binding != null) {
                    val cleanup = playerOpenCleanup(failure, plan.dac)
                    if (cleanup is PlayerOpenCleanup.Receipt) {
                        val terminal = kotlinx.coroutines.runBlocking { kotlinx.coroutines.withTimeoutOrNull(5_000) {
                            cleanup.state.first { it is UsbHostHandBack.Released || it is UsbHostHandBack.Detached || it is UsbHostHandBack.Failed }
                        } }
                        if (terminal != UsbHostHandBack.Released) throw OutputRetirementException("DSD target cleanup unresolved", failure)
                    } else if (cleanup !is PlayerOpenCleanup.NoResources) throw OutputRetirementException("DSD target cleanup unverified", failure)
                }
                refusal = failure
            }
        }
        allTargetsExhausted = true
        throw DsdSourceFailure("no_eligible_dsd_transport", refusal)
        } catch (failure: Throwable) {
            val cleanup = if (allTargetsExhausted) PlayerOpenCleanup.NoResources else playerOpenCleanup(failure, plan.dac)
            binding?.openFailed(failure, cleanup, checkNotNull(activationToken))
            if (binding != null) throw DsdBoundOpenFailure(failure, cleanup)
            throw failure
        }
    }
}
