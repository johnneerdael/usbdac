package dev.usbdac.formats.archive.dsd

/** Explicit authorization for one DSD handling path. Preservation never implies conversion. */
sealed interface DsdPlaybackPolicy {
    data object Preserve : DsdPlaybackPolicy
    data object NativeOnly : DsdPlaybackPolicy
    data object DopOnly : DsdPlaybackPolicy
    data class ConvertPcm(val conversion: DsdPcmConversionPolicy) : DsdPlaybackPolicy
}

internal enum class DsdTarget { NATIVE, DOP, PCM }

/** Ordered candidates; the caller must retire an unsuccessful preparation before trying the next. */
internal fun DsdPlaybackPolicy.targets(): List<DsdTarget> = when (this) {
    DsdPlaybackPolicy.Preserve -> listOf(DsdTarget.NATIVE, DsdTarget.DOP)
    DsdPlaybackPolicy.NativeOnly -> listOf(DsdTarget.NATIVE)
    DsdPlaybackPolicy.DopOnly -> listOf(DsdTarget.DOP)
    is DsdPlaybackPolicy.ConvertPcm -> listOf(DsdTarget.PCM)
}
