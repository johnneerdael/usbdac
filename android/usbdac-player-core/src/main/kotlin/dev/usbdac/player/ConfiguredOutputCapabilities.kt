package dev.usbdac.player

import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SampleStream

data class ConfiguredEncodedOccurrence(val periodUid: Any, val visitId: Long, val selectionRevision: Long)

/** A prospective candidate conveys no right to open output or consume media. */
@UnstableApi
data class ProspectiveOutputCandidate(val rendererCapabilities: Int, val policyRevision: Long, val routeGeneration: Long)

/** Implementations must not acquire a lease or consume a SampleStream in this query. */
@UnstableApi
interface ConfiguredOutputCapabilities {
    fun queryProspective(config: androidx.media3.exoplayer.audio.AudioOutputProvider.FormatConfig, policyRevision: Long, routeGeneration: Long): ProspectiveOutputCandidate?
}

/** A committed item is bound to the exact selected stream and period. */
@UnstableApi
class ConfiguredOutputAdmission internal constructor(val format: Format, val stream: SampleStream,
    val period: MediaSource.MediaPeriodId, val policyRevision: Long, val routeGeneration: Long,
    private val current: () -> Boolean) {
    fun isCurrent(): Boolean = current()
    fun iecSourceReference(): ConfiguredIecSourceReference? = if (isCurrent())
        (stream as? AdmittedSampleStream)?.configuredIecReference(period) else null
}

/** Output creation happens only after the router has retired its predecessor. */
@UnstableApi
sealed interface ConfiguredOutputDecision {
    data object Pcm : ConfiguredOutputDecision
    data object Pending : ConfiguredOutputDecision
    data class Unavailable(val reasonCode: String) : ConfiguredOutputDecision
    data class Prepared(val leg: ConfiguredOutputLeg) : ConfiguredOutputDecision
}
