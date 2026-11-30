package dev.usbdac.player

import androidx.media3.exoplayer.audio.AudioOutputProvider

/** Player-owned query resources are accounted separately from every physical leg. */
internal class ConfiguredCoordinatorLifetime(private val delegate: ConfiguredOutputCoordinator,
    private val ticket: PlaybackRetirementTicket) : ConfiguredOutputCoordinator {
    @Volatile private var admissionClosed = false
    private var cleanupComplete = false
    override fun wantsPcm() = delegate.wantsPcm()
    override fun pcmCandidate() = if (admissionClosed) null else delegate.pcmCandidate()
    override fun admitPcm(admission: ConfiguredOutputAdmission) = if (admissionClosed)
        ConfiguredOutputDecision.Unavailable("configured_admission_closed") else delegate.admitPcm(admission)
    // Keep an encoded claim while closing so a failed cleanup cannot cause stock fallback.
    override fun claims(format: androidx.media3.common.Format) = if (admissionClosed) true else delegate.claims(format)
    override fun query(config: AudioOutputProvider.FormatConfig) = if (admissionClosed) null else delegate.query(config)
    override fun admit(admission: ConfiguredOutputAdmission, config: AudioOutputProvider.FormatConfig) = if (admissionClosed)
        ConfiguredOutputDecision.Unavailable("configured_admission_closed") else delegate.admit(admission, config)
    override fun isCurrent(policyRevision: Long, routeGeneration: Long) = !admissionClosed && delegate.isCurrent(policyRevision, routeGeneration)
    override fun revokeIec() { if (!admissionClosed) delegate.revokeIec() }
    override fun invalidate() { if (!admissionClosed) delegate.invalidate() }
    @Synchronized override fun close() {
        admissionClosed = true
        if (cleanupComplete) return
        ticket.releaseRequested()
        try { delegate.close(); cleanupComplete = true; ticket.quiescent() }
        catch (failure: Throwable) { ticket.unknown("configured capability provider retirement unresolved"); throw failure }
    }
}
