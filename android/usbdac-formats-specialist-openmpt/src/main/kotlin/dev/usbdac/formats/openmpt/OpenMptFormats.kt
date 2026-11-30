package dev.usbdac.formats.openmpt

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
import dev.usbdac.player.PlayerExtensionBinding
import dev.usbdac.player.PlayerScopedPlaybackExtension
import dev.usbdac.player.SourceDecision
import dev.usbdac.player.DisablePlaylistPreloading

/** Development composition: essential, archive and plain OpenMPT in one Player binding. */
@OptIn(UnstableApi::class)
class OpenMptFormats(observation: NativePcmObservationChannel? = null,
    resolver: WavPackCompanionResolver? = null, private val repeatCount: Int = 0) : PlayerScopedPlaybackExtension, DisablePlaylistPreloading {
    init { require(repeatCount in 0..1) }
    private val archive = ArchiveFormats(observation, resolver)
    override fun bindForPlayer(): PlayerExtensionBinding = archive.bindWithAdditionalBackends(listOf(OpenMptBackend(repeatCount)))
    private fun unbound(): Nothing = throw IllegalStateException("OpenMptFormats must be bound to a Player")
    override fun wrapSourceFactory(stock: MediaSource.Factory, dataSources: DataSource.Factory, onDecision: (SourceDecision) -> Unit): MediaSource.Factory = unbound()
    override fun createNativeRenderer(sink: AudioSink, onDecodedOutput: (String, String, Int) -> Unit): Renderer = unbound()
    override fun isNativeFormat(format: Format): Boolean = unbound()
    override fun isRendererRetired(renderer: Renderer): Boolean = unbound()
}
