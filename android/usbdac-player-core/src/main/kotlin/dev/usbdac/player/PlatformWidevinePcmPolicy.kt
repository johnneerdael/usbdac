package dev.usbdac.player

import androidx.media3.common.MimeTypes

/** Security preference for the platform Widevine session used by direct PCM playback. */
enum class PlatformWidevineSecurityPreference { PLATFORM_DEFAULT, PREFER_L3 }

/** Direct-output preference for a platform Widevine audio session. */
data class PlatformWidevinePcmPolicy(
    val securityPreference: PlatformWidevineSecurityPreference = PlatformWidevineSecurityPreference.PREFER_L3,
    val directAudioMimeTypes: Set<String> = setOf(MimeTypes.AUDIO_FLAC),
    val allowFloatTo24: Boolean = true,
) {
    init {
        require(directAudioMimeTypes.size <= 32 && directAudioMimeTypes.all { it.startsWith("audio/") && it.length <= 128 })
    }
}
