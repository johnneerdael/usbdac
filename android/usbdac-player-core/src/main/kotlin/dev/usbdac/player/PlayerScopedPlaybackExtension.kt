package dev.usbdac.player

import androidx.media3.common.util.UnstableApi
import java.io.Closeable

/** A reusable specification can create an independent owned instance per Player. */
@UnstableApi
interface PlayerScopedPlaybackExtension : PlaybackExtension {
    fun bindForPlayer(): PlayerExtensionBinding
}

/** Close requests retirement; the binding may defer final cleanup until its periods actually retire. */
@UnstableApi
interface PlayerExtensionBinding : Closeable {
    val extension: PlaybackExtension
}

/** Scoped composition relies on actual queue createPeriod order, with speculative pool disabled. */
@UnstableApi
interface DisablePlaylistPreloading
