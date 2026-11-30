package dev.usbdac.player.digital

import android.media.AudioDeviceInfo
import android.os.Handler
import androidx.media3.common.util.UnstableApi
import dev.usbdac.player.ConfiguredOutputAdmission
import dev.usbdac.player.ConfiguredOutputDecision
import dev.usbdac.player.ConfiguredOutputLeg
import dev.usbdac.player.DigitalPlaybackComponent

/** Creates a fresh one-shot stock leg only for a committed stream and current route. */
@UnstableApi
class ConfiguredDigitalPlaybackComponent(
    private val device: AudioDeviceInfo,
    private val generation: () -> Long,
    private val handler: Handler,
    private val clock: RendererClockObserver,
    private val onOutputChanged: () -> Unit,
    private val onFailure: (DigitalFailure) -> Unit,
    private val onEvidence: (DigitalRouteEvidence) -> Unit = {},
) {
    fun admit(admission: ConfiguredOutputAdmission, prospect: ConfiguredDigitalProspect): ConfiguredOutputDecision {
        val eligible = prospect as? ConfiguredDigitalProspect.Eligible ?: return ConfiguredOutputDecision.Unavailable("unsupported_format")
        val plan = eligible.plan
        if (!admission.isCurrent() || admission.format != eligible.format || admission.policyRevision != eligible.policyRevision || admission.routeGeneration != plan.generation || generation() != plan.generation ||
            admission.format.sampleMimeType != plan.sourceMime || admission.format.sampleRate != plan.sampleRate ||
            DigitalDeviceIdentity.from(device) != plan.route.requested)
            return ConfiguredOutputDecision.Unavailable("route_or_format_changed")
        val session = DigitalPlaybackSession(device, plan, generation, handler, onOutputChanged, onFailure, clock, onEvidence, admission::isCurrent)
        return ConfiguredOutputDecision.Prepared(object : ConfiguredOutputLeg {
            override val component: DigitalPlaybackComponent = session
            override fun retirementProved() = session.retirementProved()
            override fun onRetirementProved(callback: () -> Unit) = session.onRetirementProved(callback)
            override fun close() = session.close()
        })
    }
}
