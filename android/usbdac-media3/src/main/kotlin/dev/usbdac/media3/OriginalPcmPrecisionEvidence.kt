package dev.usbdac.media3

import androidx.annotation.RestrictTo

/** Positively parsed original integer precision, never inferred from decoded container width. */
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
enum class OriginalPcmPrecisionProvenance { SOURCE_HEADER_INTEGER }
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
data class OriginalPcmPrecisionEvidence(val occurrence: NativePcmOccurrence, val bits: Int,
    val provenance: OriginalPcmPrecisionProvenance) { init { require(bits in 1..64) } }
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
interface NativeOriginalPrecisionSource { fun originalPcmPrecision(): OriginalPcmPrecisionEvidence? }

/** Actual normalized producer geometry, bound to the current renderer occurrence. */
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
interface NativeDecodedPcmEvidenceSource { fun decodedPcmEvidence(): PcmNumericDescriptor? }

/** Actual decoder identity for one current native occurrence, without source paths or codec data. */
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
data class NativeCodecEvidence(val occurrence: NativePcmOccurrence, val inputMime: String?, val decoder: String?, val engineVersion: String?, val settings: String?)
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
interface NativeCodecEvidenceSource { fun nativeCodecEvidence(): NativeCodecEvidence? }
