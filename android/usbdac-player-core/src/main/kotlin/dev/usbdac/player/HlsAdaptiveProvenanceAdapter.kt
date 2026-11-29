package dev.usbdac.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.hls.HlsDataSourceFactory
import androidx.media3.exoplayer.hls.HlsExtractorFactory
import androidx.media3.exoplayer.hls.playlist.DefaultHlsPlaylistParserFactory
import androidx.media3.exoplayer.hls.playlist.DefaultHlsPlaylistTracker
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistTracker
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParserFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.upstream.ParsingLoadable

/** Optional SDK adapter; actual HLS parsing/loading remains Media3's. */
@OptIn(UnstableApi::class)
internal class HlsAdaptiveProvenanceAdapter : AdaptiveProtocolAdapter {
    override fun factory(dataSources: DataSource.Factory, state: AdaptiveManifestProvenance): MediaSource.Factory {
        val original = DefaultHlsPlaylistParserFactory()
        val parser = object : HlsPlaylistParserFactory {
            override fun createPlaylistParser(): ParsingLoadable.Parser<HlsPlaylist> = wrap(original.createPlaylistParser())
            override fun createPlaylistParser(multivariantPlaylist: HlsMultivariantPlaylist, previousMediaPlaylist: HlsMediaPlaylist?): ParsingLoadable.Parser<HlsPlaylist> =
                wrap(original.createPlaylistParser(multivariantPlaylist, previousMediaPlaylist))
            private fun wrap(delegate: ParsingLoadable.Parser<HlsPlaylist>): ParsingLoadable.Parser<HlsPlaylist> {
                val sourceEpoch = state.currentEpoch()
                return ParsingLoadable.Parser<HlsPlaylist> { uri, input ->
                val observed = ManifestEvidenceInput(input)
                val parsed = delegate.parse(uri, observed)
                try {
                val text = observed.completeText()
                val rawClear = text != null && text.lineSequence().none { line ->
                    val tag = line.trim()
                    tag.startsWith("#EXT-X-SESSION-KEY:") || (tag.startsWith("#EXT-X-KEY:") && !Regex("^#EXT-X-KEY:METHOD=NONE(?:,.*)?$").matches(tag))
                }
                when (parsed) {
                    is HlsMultivariantPlaylist -> {
                        val entries = (parsed.variants.mapIndexed { index, variant -> AdaptiveManifestProvenance.Representation("variant:$index", variant.format, variant.url) } +
                            parsed.audios.mapIndexedNotNull { index, audio -> audio.url?.let { AdaptiveManifestProvenance.Representation("audio:$index", audio.format, it) } })
                        state.master(sourceEpoch, rawClear && parsed.sessionKeyDrmInitData.isEmpty() && parsed.contentSteeringInfo == null, entries)
                    }
                    is HlsMediaPlaylist -> {
                        fun clear(segment: HlsMediaPlaylist.SegmentBase): Boolean = segment.drmInitData == null && segment.fullSegmentEncryptionKeyUri == null &&
                            segment.initializationSegment?.let { it.drmInitData == null && it.fullSegmentEncryptionKeyUri == null } != false
                        val mediaClear = parsed.protectionSchemes == null && parsed.segments.all { segment -> clear(segment) && segment.parts.all(::clear) } && parsed.trailingParts.all(::clear)
                        // Configuration and discontinuity are checked against each selected actual load.
                        // Playlist reloads do not revoke an unchanged in-flight receipt.
                        state.playlist(sourceEpoch, uri, rawClear && mediaClear, -1, "selected-load")
                    }
                    else -> state.revoke(sourceEpoch)
                }
                } catch (_: Exception) { state.revoke(sourceEpoch) }
                parsed
            }
            }
        }
        val snapshots = state.hlsSnapshots
        val opens = state.hlsOpens
        val scopes = state.hlsScopes
        val observedSources = ObservedHlsDataSourceFactory(HlsDataSourceFactory { dataSources.createDataSource() }, opens, scopes)
        val tracker = HlsPlaylistTracker.Factory { sourceFactory, policy, playlistParser, cmcd, executor ->
            ObservedHlsPlaylistTracker(DefaultHlsPlaylistTracker.FACTORY.createTracker(sourceFactory, policy, playlistParser, cmcd, executor), state, snapshots) { opens.clear(); scopes.clear(); state.hlsLoadEvents.clear(); state.hlsInitializations.clear(); state.hlsFragments.clear(); state.hlsBoxes.clear() }
        }
        return HlsMediaSource.Factory(observedSources).setPlaylistParserFactory(parser).setPlaylistTrackerFactory(tracker)
            .setExtractorFactory(ObservedHlsExtractorFactory(HlsExtractorFactory.DEFAULT, scopes))
    }
}
