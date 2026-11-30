package dev.usbdac.player

import androidx.annotation.RestrictTo

/** Configured-only protected output intent; legacy Widevine policy semantics are unchanged. */
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
enum class ConfiguredProtectedTarget { ANDROID, USB_PREFERRED, USB_REQUIRED, SELECTED_DIGITAL }
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
enum class ProtectedPcmEligibility { ANDROID_ONLY, READABLE_PLATFORM_AUDIO, MIME_RESTRICTED }
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
data class ConfiguredProtectedPcmPolicy(
    val target: ConfiguredProtectedTarget,
    val security: PlatformWidevineSecurityPreference,
    val eligibility: ProtectedPcmEligibility,
    val restrictedMimeTypes: Set<String>,
    val allowConversion: Boolean,
    val allowWidening: Boolean,
    val requireHardwareVolume: Boolean,
    val allowFloatTo24: Boolean,
) {
    init {
        require((eligibility == ProtectedPcmEligibility.MIME_RESTRICTED) == restrictedMimeTypes.isNotEmpty())
        require(restrictedMimeTypes.size <= 32 && restrictedMimeTypes.all { mime ->
            mime.length in 1..128 && mime.startsWith("audio/") && mime.all { it in 'a'..'z' || it in '0'..'9' || it in "/._+-" }
        })
        require(target != ConfiguredProtectedTarget.ANDROID || eligibility == ProtectedPcmEligibility.ANDROID_ONLY)
    }
    val permitsAndroidFallback: Boolean get() = target != ConfiguredProtectedTarget.USB_REQUIRED && target != ConfiguredProtectedTarget.SELECTED_DIGITAL
}
