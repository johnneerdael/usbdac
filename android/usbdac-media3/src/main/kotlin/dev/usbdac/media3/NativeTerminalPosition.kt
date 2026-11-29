package dev.usbdac.media3

import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.MediaSource
import java.math.BigInteger

@UnstableApi
enum class NativeEndpointAuthority { EXACT_SOURCE_LENGTH, VERIFIED_RENDERED_END }

@UnstableApi
data class NativeFiniteEndpoint(val frame: Long, val sampleRate: Int, val authority: NativeEndpointAuthority,
    val identity: NativePcmOccurrence) {
    init { require(frame >= 0 && sampleRate > 0 && identity.trackId != null) }
    fun positionUs(): Long = BigInteger.valueOf(frame).multiply(BigInteger.valueOf(1_000_000))
        .divide(BigInteger.valueOf(sampleRate.toLong())).longValueExact()
}

@UnstableApi
data class NativeSeekPositionAck(val rawTargetUs: Long, val requestedFrame: Long, val actualFrame: Long,
    val sampleRate: Int, val atEnd: Boolean, val method: String, val identity: NativePcmOccurrence, val intentFence: Long? = null)

@UnstableApi
data class NativeSeekIntent(val fence: Long, val outerPeriodId: MediaSource.MediaPeriodId, val baseline: NativePcmOccurrence,
    val targetUs: Long, val bindingFence: Long)

@UnstableApi
enum class NativeSeekIntentOutcome { SOURCE_EPOCH_CLAIMED, NO_SOURCE_RESET, SUPERSEDED, UNCORRELATED }

@UnstableApi
interface NativeSeekIntentScope {
    fun claim(targetUs: Long, before: NativePcmOccurrence, after: NativePcmOccurrence): Long?
}

@UnstableApi
interface NativeSeekIntentReceiver { fun setNativeSeekIntentScope(scope: NativeSeekIntentScope?) }

@UnstableApi
data class NativeTerminalPosition(val identity: NativePcmOccurrence, val endpoint: NativeFiniteEndpoint?,
    val seek: NativeSeekPositionAck?, val sourceEnded: Boolean, val presentationEnded: Boolean = false)

@UnstableApi
interface NativeTerminalPositionStream { fun nativeTerminalPosition(): NativeTerminalPosition? }

@UnstableApi
data class NativeTerminalClockPosition(val position: NativeTerminalPosition, val rendererOffsetUs: Long)

@UnstableApi
interface NativeTerminalClockSource { fun nativeTerminalPosition(): NativeTerminalClockPosition? }

@UnstableApi
data class NativePresentedTerminal(val position: NativeTerminalPosition, val periodId: MediaSource.MediaPeriodId,
    val rendererOffsetUs: Long, val bindingFence: Long, val intentFence: Long)
