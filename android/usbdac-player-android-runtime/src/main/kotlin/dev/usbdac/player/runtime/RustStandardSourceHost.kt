package dev.usbdac.player.runtime

import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource

/** Optional Android host capability for standard Rust players.
 * Implement on the Application of the Context passed to attach to supply the actual
 * Media3 source factory. Grants, headers, cache, range and cancellation remain host-owned;
 * none of those values cross the Rust wire or enter diagnostics. The factory is used only
 * by standard 1.2 playback handles, in either Android or selected-USB PCM mode.
 */
@UnstableApi
interface RustStandardSourceHost {
    fun createRustStandardDataSourceFactory(): DataSource.Factory
}
