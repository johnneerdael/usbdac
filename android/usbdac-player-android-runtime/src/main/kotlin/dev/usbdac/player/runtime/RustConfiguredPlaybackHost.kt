package dev.usbdac.player.runtime

import androidx.media3.common.util.UnstableApi
import dev.usbdac.player.standard.StandardPlaybackConfiguration

/** Immutable wire intent: no device, DRM secret or qualification authority crosses the bridge. */
@UnstableApi
data class RustConfiguredPlaybackRequest internal constructor(
    val pcmMode: Int, val pcmFlags: Int, val digitalMode: Int, val confirmation: Int,
    val preservation: Int, val fallbackMask: Int, val iecEnabled: Boolean, val iecCodecMask: Int,
    val iecSelection: Int, val iecSelectionCodecMask: Int, val dsdIntent: Int, val drmRoute: Int,
    val drmBinding: Int, val drmPcmFlags: Int, val drmMimes: List<String>,
)
@UnstableApi
interface RustConfiguredPlaybackHost {
    fun createRustConfiguredPlaybackBinding(request: RustConfiguredPlaybackRequest): RustConfiguredPlaybackBinding
}
/** One fresh binding for exactly one reserved playback. */
@UnstableApi
interface RustConfiguredPlaybackBinding : AutoCloseable {
    val configuration: StandardPlaybackConfiguration
    val playbackHost: dev.usbdac.player.standard.StandardPlaybackHost
    fun bindToPlayer(playerIdentity: Long): ConfiguredPlaybackHostLease
}
/** Runtime-owned capability; close only after its player and bound resources retire. */
@UnstableApi
interface ConfiguredPlaybackHostLease : AutoCloseable {
    val drmBinding: RustPlatformDrmBinding? get() = null
}
