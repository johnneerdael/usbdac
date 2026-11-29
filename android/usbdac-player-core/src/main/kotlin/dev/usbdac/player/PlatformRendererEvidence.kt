package dev.usbdac.player

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.MediaSource

/** Binds a real renderer failure to the exact stream, period and DRM attempt. */
@OptIn(UnstableApi::class)
internal data class PlatformRendererFailureEvidence(
    val stream: AdmittedSampleStream,
    val period: MediaSource.MediaPeriodId,
    val attempt: PlatformDrmAttemptReceipt,
    val failure: PlatformFallbackFailure,
    val original: Throwable,
    val codecGeneration: Long,
    val inputFormat: androidx.media3.common.Format,
)

internal data class PlatformRendererResetEvidence(val renderer: Any, val codecGeneration: Long,
    val failure: PlatformRendererFailureEvidence?, val success: Boolean)

internal class PlatformPredecessorWitness internal constructor(val failure: PlatformRendererFailureEvidence,
    val routerIdentity: Any, val leaseToken: Long)
