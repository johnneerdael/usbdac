package dev.usbdac.formats.vgmstream

import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.source.MediaSource
import dev.usbdac.formats.archive.ArchiveFormats
import dev.usbdac.formats.archive.WavPackCompanionResolver
import dev.usbdac.media3.NativePcmObservationChannel
import dev.usbdac.player.DisablePlaylistPreloading
import dev.usbdac.player.PlayerExtensionBinding
import dev.usbdac.player.PlayerScopedPlaybackExtension
import dev.usbdac.player.SourceDecision

/** Private opt-in composition. Stereo requires an association-scoped trusted FL/FR map. */
@OptIn(UnstableApi::class)
public class VgmstreamFormats(
    observation: NativePcmObservationChannel? = null,
    resolver: WavPackCompanionResolver? = null,
    selections: Map<String, VgmstreamSelection> = emptyMap(),
) : PlayerScopedPlaybackExtension, DisablePlaylistPreloading {
    private val archive = ArchiveFormats(observation, resolver)
    private val choices = selections.toMap()
    override fun bindForPlayer(): PlayerExtensionBinding = archive.bindWithAdditionalBackends(listOf(VgmstreamBackend(choices)))
    private fun unbound(): Nothing = throw IllegalStateException("VgmstreamFormats must be bound to a Player")
    override fun wrapSourceFactory(stock: MediaSource.Factory, dataSources: DataSource.Factory, onDecision: (SourceDecision) -> Unit): MediaSource.Factory = unbound()
    override fun createNativeRenderer(sink: AudioSink, onDecodedOutput: (String, String, Int) -> Unit): Renderer = unbound()
    override fun isNativeFormat(format: Format): Boolean = unbound()
    override fun isRendererRetired(renderer: Renderer): Boolean = unbound()
}
