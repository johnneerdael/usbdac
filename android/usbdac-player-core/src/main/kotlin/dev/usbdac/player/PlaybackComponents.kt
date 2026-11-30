package dev.usbdac.player

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.MediaSource

/** External sources require caller attestation of their clear origin before admission checks. */
@OptIn(UnstableApi::class)
object PlaybackComponents {
    fun admitTrustedClearSource(source: MediaSource, trustedClear: Boolean): MediaSource {
        require(trustedClear) { "External source provenance must be explicitly trusted clear" }
        require(source.mediaItem.localConfiguration?.drmConfiguration == null) { "Protected media item" }
        return AdmittedMediaSource(source)
    }
}
