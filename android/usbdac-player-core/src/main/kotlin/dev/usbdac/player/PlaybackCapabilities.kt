package dev.usbdac.player

data class PlaybackCapabilities(
    val distribution: String = "INCOMPLETE",
    val decoding: String = "platform-dependent stock Media3",
    val directPcmChannels: Int = 2,
    val nativeFormatBackend: Boolean = false,
    val nativeQualification: String? = null,
    val dsdFileRenderer: Boolean = false,
    val customIecOutput: Boolean = false,
    val namedPcmLayouts: Boolean = false,
    val namedPcmQualification: String? = null,
)
