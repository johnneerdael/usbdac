package dev.usbdac.player.runtime

/** This internal milestone is not the standard playback distribution. */
internal object RuntimeManifest {
    const val COMPLETENESS = "INCOMPLETE"
    const val POSITION_PRECISION = "MEDIA3_MILLISECONDS"
    const val EXACT_POSITION = "UNAVAILABLE_COMMON_RENDERER_PENDING"
    const val RESOURCE_RETIREMENT = "UNRESOLVED_COMMON_RETIREMENT_PENDING"
}
