package dev.usbdac.player

import androidx.media3.common.util.UnstableApi

/** Owns a fresh component and its exact physical retirement proof for one admitted occurrence. */
@UnstableApi
interface ConfiguredOutputLeg : AutoCloseable {
    val component: DigitalPlaybackComponent
    /** True only for a transport that cannot accept ordinary PCM attenuation. */
    val carriesEncoded: Boolean get() = true
    val isIec: Boolean get() = false
    /** True only after output, provider, callbacks and component have all retired. */
    fun retirementProved(): Boolean
    /** Called only after exact output and provider retirement are proved. */
    fun onRetirementProved(callback: () -> Unit) {}
}
