package dev.usbdac.player

import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.source.MediaSource

/** Internal milestone component contract; admission wraps the returned source factory. */
@UnstableApi
interface PlaybackExtension {
    fun wrapSourceFactory(stock: MediaSource.Factory, dataSources: DataSource.Factory, onDecision: (SourceDecision) -> Unit): MediaSource.Factory
    fun createNativeRenderer(sink: AudioSink, onDecodedOutput: (String, String, Int) -> Unit): Renderer
    fun isNativeFormat(format: Format): Boolean
    fun isRendererRetired(renderer: Renderer): Boolean
}

/** Per-player source decision made from the caller's selected output policy. */
@UnstableApi
interface NativeEncodedPcmSelection {
    fun bindNativeEncodedPcm(provider: PlaybackRouteProvider)
}
