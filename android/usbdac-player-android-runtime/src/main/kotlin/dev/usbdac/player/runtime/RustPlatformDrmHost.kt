package dev.usbdac.player.runtime

import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider

/** Application capability. Credentials and DRM configuration stay in the Android host. */
@UnstableApi
interface RustPlatformDrmHost {
    /** Return a fresh binding for one playback; it must not be shared by concurrent players. */
    fun createRustPlatformDrmBinding(): RustPlatformDrmBinding
}

/** Owned by one runtime playback until its source and DRM retirement is established. */
@UnstableApi
interface RustPlatformDrmBinding : dev.usbdac.player.standard.ConfiguredDrmBinding {
    /** Null uses Media3's standard provider and the item's ordinary DRM configuration. */
    override val provider: DrmSessionManagerProvider?
    /** Attach caller-owned DRM configuration without changing the requested source URI. */
    override fun configureMediaItem(item: MediaItem): MediaItem
    /** Called only after the runtime has proof the playback resources are retired. */
    fun retire()
}
