package dev.usbdac.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistTracker

/** Bounded observations of snapshots returned by the actual stock tracker.
 * A snapshot alone never authorizes an AU or identifies a selected load. */
@OptIn(UnstableApi::class)
internal class HlsSelectedSnapshots {
    data class Snapshot(val sourceEpoch: Long, val playlist: Uri, val revision: Long, val actual: HlsMediaPlaylist)
    private val values = ArrayList<Snapshot>()
    private var nextRevision = 0L
    private var master: Pair<Long, HlsMultivariantPlaylist>? = null
    private var available = true
    @Synchronized fun observe(epoch: Long, uri: Uri, actual: HlsMediaPlaylist) {
        if (!available) return
        val previous = values.lastOrNull { it.sourceEpoch == epoch && it.playlist == uri }
        if (previous?.actual === actual) return
        // Do not evict an in-flight snapshot and pretend that its proof survived.
        if (values.size >= 128 || nextRevision == Long.MAX_VALUE) { available = false; return }
        values.add(Snapshot(epoch, uri, ++nextRevision, actual))
    }
    @Synchronized fun observeMaster(epoch: Long, actual: HlsMultivariantPlaylist) { if (available) master = epoch to actual }
    @Synchronized fun master(): Pair<Long, HlsMultivariantPlaylist>? = if (available) master else null
    @Synchronized fun snapshot(): List<Snapshot> = if (available) values.toList() else emptyList()
    @Synchronized fun clear() { values.clear(); master = null; available = true; nextRevision = 0L }
}

/** Observe only actual playback snapshot calls; all tracker behavior remains delegated. */
@OptIn(UnstableApi::class)
internal class ObservedHlsPlaylistTracker(
    private val delegate: HlsPlaylistTracker,
    private val state: AdaptiveManifestProvenance,
    private val observations: HlsSelectedSnapshots,
    private val clearOpens: () -> Unit,
) : HlsPlaylistTracker by delegate {
    override fun getMultivariantPlaylist(): HlsMultivariantPlaylist? = delegate.multivariantPlaylist?.also {
        observations.observeMaster(state.currentEpoch(), it)
    }
    override fun getPlaylistSnapshot(url: Uri, isForPlayback: Boolean): HlsMediaPlaylist? {
        val snapshot = delegate.getPlaylistSnapshot(url, isForPlayback)
        if (isForPlayback && snapshot != null) observations.observe(state.currentEpoch(), url, snapshot)
        return snapshot
    }
    override fun stop() {
        try { delegate.stop() } finally { observations.clear(); clearOpens() }
    }
}
