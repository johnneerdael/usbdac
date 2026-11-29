package dev.usbdac.player

import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioOutputProvider

/** Per-player query and selected-occurrence admission. Queries must never open an output. */
@UnstableApi
interface ConfiguredOutputCoordinator : AutoCloseable {
    fun wantsPcm(): Boolean = false
    fun pcmCandidate(): ProspectiveOutputCandidate? = null
    fun admitPcm(admission: ConfiguredOutputAdmission): ConfiguredOutputDecision = ConfiguredOutputDecision.Unavailable("pcm_unavailable")
    fun claims(format: androidx.media3.common.Format): Boolean
    fun query(config: AudioOutputProvider.FormatConfig): ProspectiveOutputCandidate?
    fun admit(admission: ConfiguredOutputAdmission, config: AudioOutputProvider.FormatConfig): ConfiguredOutputDecision
    fun isCurrent(policyRevision: Long, routeGeneration: Long): Boolean
    fun revokeIec() {}
    fun invalidate()
}
