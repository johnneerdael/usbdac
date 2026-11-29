package dev.usbdac.player

import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.source.MediaSource

/** Builder-issued provenance for its own default factory; caller factories receive no origin. */
@UnstableApi
class DefaultDataSourceOrigin internal constructor(private val factory: DataSource.Factory) {
    fun authorizes(candidate: DataSource.Factory): Boolean = candidate === factory
}

/** Additive opt-in; existing PlaybackExtension implementations keep their original contract. */
@UnstableApi
interface DefaultSourcePlaybackExtension : PlaybackExtension {
    fun wrapSourceFactory(stock: MediaSource.Factory, dataSources: DataSource.Factory,
        origin: DefaultDataSourceOrigin, onDecision: (SourceDecision) -> Unit): MediaSource.Factory
}
