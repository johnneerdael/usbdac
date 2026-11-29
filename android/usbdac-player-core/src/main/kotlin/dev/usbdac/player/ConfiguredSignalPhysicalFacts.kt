@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.usbdac.player

import dev.usbdac.PlayerPcmProgress
import dev.usbdac.WriteFormat
import dev.usbdac.media3.PcmNumericDescriptor
import dev.usbdac.media3.PlayerPcmTransformDependency
import dev.usbdac.media3.PlayerPcmTransformSummary

/** One playback-worker capture; nullable facts remain unknown rather than inferred. */
@androidx.annotation.RestrictTo(androidx.annotation.RestrictTo.Scope.LIBRARY_GROUP)
data class ConfiguredSignalPhysicalFacts(
    val visit: Long,
    val selectionRevision: Long,
    val configurationRevision: Long,
    val decodedNumeric: PcmNumericDescriptor?,
    val originalSourcePrecisionBits: Int?,
    val outputFormat: WriteFormat?,
    val physicalFormat: WriteFormat?,
    val actualOutput: ConfiguredActualOutput?,
    val physicalDomain: ConfiguredFrameDomain?,
    val physicalOutputEpoch: Long?,
    /** Device/track progress counter is an estimate, not proof of acoustic presentation. */
    val physicalPlayedIsPresentationEstimate: Boolean?,
    val progress: PlayerPcmProgress?,
    val dependencies: List<PlayerPcmTransformDependency>,
    val summaries: List<PlayerPcmTransformSummary>,
    val routeObserved: Boolean?,
    val acceptedPresentationUnknown: Boolean?,
    val decodedFormat: androidx.media3.common.Format? = null,
    val directAcceptedFrames: Long? = null,
    val directPresentedFrames: Long? = null,
    val directPendingFrames: Long? = null,
    val processing: ConfiguredProcessing? = null,
    val payload: ConfiguredPayload? = null,
    val inputMime: String? = null,
    val decoder: String? = null,
    val engineVersion: String? = null,
    val settings: String? = null,
    val jocMetadataPresent: Boolean? = null,
    val encodedTrackConfig: androidx.media3.exoplayer.audio.AudioSink.AudioTrackConfig? = null,
)

@androidx.annotation.RestrictTo(androidx.annotation.RestrictTo.Scope.LIBRARY_GROUP)
interface ConfiguredSignalFactsSource {
    fun captureConfiguredPhysicalFacts(visit: Long, selectionRevision: Long): ConfiguredSignalPhysicalFacts?
}
