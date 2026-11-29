package dev.usbdac.player.runtime

import android.content.Context
import android.os.Handler
import dev.usbdac.player.digital.DigitalCapabilities
import dev.usbdac.player.standard.*

/** Default host supplies only Android PCM and Media3's existing input behavior. */
internal fun defaultRustConfiguredBinding(request: RustConfiguredPlaybackRequest): RustConfiguredPlaybackBinding? {
    if (request.pcmMode != 0 || request.digitalMode != 0 || request.iecEnabled || request.iecSelection != 0 ||
        request.dsdIntent !in 0..1 || request.drmRoute != 0 || request.drmBinding != 0 || request.drmPcmFlags != 0 || request.drmMimes.isNotEmpty()) return null
    val dsd = if (request.dsdIntent == 1) ConfiguredDsdInput.ConvertPcm else ConfiguredDsdInput.StandardPcmDefault
    return object : RustConfiguredPlaybackBinding {
        override val configuration = StandardPlaybackConfiguration(input = StandardInputSettings(dsd = dsd, drm = ConfiguredDrmInput.FollowPcm))
        override val playbackHost: StandardPlaybackHost = object : StandardPlaybackHost {
            override fun selectedDigitalDevice(route: DigitalRouteReference): android.media.AudioDeviceInfo = error("No selected digital route")
            override fun digitalCapabilities(context: Context, handler: Handler) = DigitalCapabilities(context, handler) { }
        }
        override fun bindToPlayer(playerIdentity: Long): ConfiguredPlaybackHostLease {
            check(playerIdentity > 0)
            return object : ConfiguredPlaybackHostLease { override fun close() = Unit }
        }
        override fun close() = Unit
    }
}
