@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.usbdac.media3

import androidx.annotation.RestrictTo
import java.nio.ByteBuffer

@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
interface PlayerPcmOriginPermit {
    fun mayDeliver(): Boolean
    fun retired(result: PlayerPcmOriginRetirement)
}

@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
data class PlayerPcmOriginOffer(val occurrence: NativePcmOccurrence, val sourceRange: PcmFrameRange,
    val frameBytes: Int, val originalPosition: Int, val originalLimit: Int, val permit: PlayerPcmOriginPermit) {
    init {
        require(sourceRange.domain == PcmFrameDomain.SOURCE && frameBytes > 0 && originalPosition >= 0 && originalLimit >= originalPosition)
        require(Math.multiplyExact(sourceRange.frames, frameBytes.toLong()) == (originalLimit - originalPosition).toLong())
    }
}

@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
enum class OriginOfferResult { BOUND, BACKPRESSURE, UNAVAILABLE }
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
enum class PlayerPcmOriginAdmission { AVAILABLE, WAITING, UNAVAILABLE }
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
enum class OriginCancellation { SEEK, RELEASE, POLICY }
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
enum class PlayerPcmOriginDisposition { PHYSICALLY_ACCEPTED, INTENTIONAL_TRIM, SEEK_CANCELLED, RELEASE_CANCELLED, POLICY_CANCELLED }

@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
class PlayerPcmOriginRetirement internal constructor(val offer: PlayerPcmOriginOffer, val occurrence: NativePcmOccurrence,
    val ledgerEpoch: Long, val sourceRange: PcmFrameRange, val disposition: PlayerPcmOriginDisposition,
    val outputRange: PcmFrameRange?)

@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
class PlayerPcmOriginTransfer internal constructor(val owned: PlayerPcmOwnedRange,
    val occurrence: NativePcmOccurrence, val sourceRange: PcmFrameRange)

@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
interface PlayerPcmOriginSink {
    /** Pure cached precommit query; does not open output or mint write authority. */
    fun queryOriginAdmission(format: androidx.media3.common.Format, layout: PcmLayoutDescriptor?,
        numericKind: NativePcmNumericKind, validBits: Int?): PlayerPcmOriginAdmission
    fun beginOrigin(offer: PlayerPcmOriginOffer, buffer: ByteBuffer): OriginOfferResult
    /** Retire an explicitly discarded producer prefix after beginOrigin bound the original buffer. */
    fun retireOriginTrim(offer: PlayerPcmOriginOffer, buffer: ByteBuffer, trimmedFrames: Long): Boolean
    fun takeOriginTransfers(buffer: ByteBuffer): List<PlayerPcmOriginTransfer>
    fun endOriginInput(buffer: ByteBuffer)
    fun cancelOrigin(offer: PlayerPcmOriginOffer, reason: OriginCancellation)
}

@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
interface PlayerPcmOriginDeliveryScope {
    fun admits(occurrence: NativePcmOccurrence, ledgerEpoch: Long, configurationRevision: Long): Boolean
}

@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
interface PlayerPcmOriginScopeSink { fun bindOriginDeliveryScope(scope: PlayerPcmOriginDeliveryScope?) }

@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
class PlayerPcmFrameMapping(val inputSampleBytes: Int, val outputSampleBytes: Int, val channels: Int, wireToInput: List<Int>) {
    val wireToInput: List<Int> = java.util.Collections.unmodifiableList(wireToInput.toList())
    val inputFrameBytes: Int = Math.multiplyExact(inputSampleBytes, channels)
    val outputFrameBytes: Int = Math.multiplyExact(outputSampleBytes, channels)
    init { require(inputSampleBytes in 1..4 && outputSampleBytes in 1..4 && channels > 0 &&
        inputFrameBytes <= 65_536 && outputFrameBytes <= 65_536 && wireToInput.size == channels && wireToInput.toSet() == (0 until channels).toSet()) }
}

/** Explicit cached authority for a source that can bind physical origin receipts. */
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
interface PlayerPcmOriginOutputCapability {
    fun queryOriginOutput(format: androidx.media3.common.Format, layout: PcmLayoutDescriptor?,
        numericKind: NativePcmNumericKind, validBits: Int?): PlayerPcmOriginAdmission
}
