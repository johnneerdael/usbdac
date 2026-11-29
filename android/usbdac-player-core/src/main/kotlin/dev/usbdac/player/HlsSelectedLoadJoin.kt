package dev.usbdac.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.UriUtil
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.source.MediaSource

internal data class HlsInitMapIdentity(val uri: Uri, val offset: Long, val length: Long)

/** A uniquely correlated load candidate. It is not yet an admitted sample or init receipt. */
@OptIn(UnstableApi::class)
internal data class HlsSelectedLoadCandidate(
    val sourceEpoch: Long, val period: MediaSource.MediaPeriodId, val loadTaskId: Long,
    val owner: Long, val openSession: Long, val playlist: Uri, val snapshotRevision: Long,
    val mediaSequence: Long, val partIndex: Int?, val discontinuity: Long, val initMap: HlsInitMapIdentity?,
    val extractorGeneration: Long, val trackId: Int, val effectiveUri: Uri, val sample: HlsProducerScopes.Sample,
    val originalDataSpec: DataSpec, val attempts: List<Pair<Long, Long>>, val open: HlsObservedOpens.Open,
)

/** Join only actual public callbacks and exact bytes; ambiguity leaves stock untouched. */
@OptIn(UnstableApi::class)
internal object HlsSelectedLoadJoin {
    private data class Occurrence(val playlist: Uri, val revision: Long, val sequence: Long, val part: Int?,
        val discontinuity: Long, val init: HlsInitMapIdentity?, val durationUs: Long)
    private fun sameResourceRequest(a: DataSpec, b: DataSpec): Boolean = a.uri == b.uri &&
        a.uriPositionOffset == b.uriPositionOffset && a.httpMethod == b.httpMethod &&
        a.httpRequestHeaders == b.httpRequestHeaders && a.key == b.key && a.flags == b.flags &&
        ((a.httpBody == null && b.httpBody == null) || (a.httpBody != null && b.httpBody != null && a.httpBody!!.contentEquals(b.httpBody!!)))
    internal fun isSubrange(original: DataSpec, attempt: DataSpec): Boolean {
        if (!sameResourceRequest(original, attempt) || attempt.position < original.position) return false
        val offset = try { Math.subtractExact(attempt.position, original.position) } catch (_: ArithmeticException) { return false }
        if (original.length == C.LENGTH_UNSET.toLong()) return attempt.length == C.LENGTH_UNSET.toLong()
        if (offset > original.length) return false
        return attempt.length == original.length - offset
    }
    private fun strongValidator(open: HlsObservedOpens.Open): String? = open.responseHeaders.entries
        .firstOrNull { it.key.equals("ETag", ignoreCase = true) }?.value?.singleOrNull()
        ?.takeIf { it.length >= 2 && it.first() == '"' && it.last() == '"' && !it.startsWith("W/", ignoreCase = true) }
    internal fun combineAttempts(state: AdaptiveManifestProvenance, epoch: Long, generation: Long,
        original: DataSpec, selected: HlsObservedOpens.Open): Pair<HlsObservedOpens.Open, List<Pair<Long, Long>>>? {
        val scopes = state.hlsScopes.snapshot().filter { !it.input && it.call.sourceEpoch == epoch && it.call.generation == generation }
        val openSnapshot = state.hlsOpens.snapshot()
        try {
        val attempts = openSnapshot.filter { candidate -> candidate.sourceEpoch == epoch &&
            isSubrange(original, candidate.request) && candidate.effectiveUri == selected.effectiveUri &&
            (scopes.any { it.owner == candidate.owner && it.session == candidate.session } ||
                state.hlsScopes.hasEdge(epoch, generation, candidate.owner, candidate.session)) }
            .sortedBy { it.request.position }
        if (attempts.none { it.owner == selected.owner && it.session == selected.session }) return null
        if (attempts.size > 1) {
            val validator = strongValidator(selected) ?: return null
            if (attempts.any { strongValidator(it) != validator }) return null
        }
        val pieces = ArrayList<Pair<Long, HlsByteView>>()
        val accepted = ArrayList<Pair<Long, Long>>()
        var extent = 0L
        for (attempt in attempts) {
            val offset = try { Math.subtractExact(attempt.retainedPosition, original.position) } catch (_: ArithmeticException) { return null }
            if (offset < 0) continue
            val at = offset
            val attemptEnd = try { Math.addExact(at, attempt.bytes.size) } catch (_: ArithmeticException) { return null }
            for ((otherAt, other) in pieces) {
                val start = maxOf(at, otherAt)
                val otherEnd = try { Math.addExact(otherAt, other.size) } catch (_: ArithmeticException) { return null }
                val end = minOf(attemptEnd, otherEnd)
                var checked = start
                while (checked < end) {
                    val count = minOf(65536L, end - checked).toInt()
                    val a = other.read(checked - otherAt, count) ?: return null
                    val b = attempt.bytes.read(checked - at, count) ?: return null
                    if (!a.contentEquals(b)) return null
                    checked += count
                }
            }
            pieces.add(at to attempt.bytes)
            extent = maxOf(extent, attemptEnd)
            accepted.add(attempt.owner to attempt.session)
        }
        if (accepted.none { it.first == selected.owner && it.second == selected.session }) return null
        return selected.copy(request = original, retainedPosition = original.position, bytes = HlsCombinedByteView(pieces, extent)) to accepted
        } finally { openSnapshot.forEach { it.bytes.close() } }
    }
    private fun mapIdentity(base: String, init: HlsMediaPlaylist.Segment?): HlsInitMapIdentity? = init?.let {
        HlsInitMapIdentity(UriUtil.resolveToUri(base, it.url), it.byteRangeOffset, it.byteRangeLength)
    }
    private fun occurrence(snapshot: HlsSelectedSnapshots.Snapshot, request: DataSpec): List<Occurrence> {
        val playlist = snapshot.actual
        val result = ArrayList<Occurrence>()
        fun add(unit: HlsMediaPlaylist.SegmentBase, sequence: Long, part: Int?) {
            if (unit is HlsMediaPlaylist.Part && unit.isPreload || unit.hasGapTag || unit.drmInitData != null ||
                unit.fullSegmentEncryptionKeyUri != null || unit.initializationSegment?.let {
                    it.drmInitData != null || it.fullSegmentEncryptionKeyUri != null
                } == true) return
            if (UriUtil.resolveToUri(playlist.baseUri, unit.url) != request.uri || unit.byteRangeOffset != request.position ||
                unit.byteRangeLength != request.length) return
            result.add(Occurrence(snapshot.playlist, snapshot.revision, sequence, part,
                playlist.discontinuitySequence.toLong() + unit.relativeDiscontinuitySequence,
                mapIdentity(playlist.baseUri, unit.initializationSegment), unit.durationUs))
        }
        playlist.segments.forEachIndexed { index, segment ->
            val sequence = Math.addExact(playlist.mediaSequence, index.toLong())
            add(segment, sequence, null)
            segment.parts.forEachIndexed { part, item -> add(item, sequence, part) }
        }
        val sequence = Math.addExact(playlist.mediaSequence, playlist.segments.size.toLong())
        playlist.trailingParts.forEachIndexed { part, item -> add(item, sequence, part) }
        return result
    }
    fun candidate(state: AdaptiveManifestProvenance, period: MediaSource.MediaPeriodId,
        sample: HlsProducerScopes.Sample): HlsSelectedLoadCandidate? {
        if (sample.encrypted || !sample.adjusterInitialized || sample.bytes.isEmpty()) return null
        val epoch = state.currentEpoch()
        if (sample.call.sourceEpoch != epoch || !state.hlsScopes.generationValid(sample.call.generation)) return null
        val spans = state.hlsScopes.snapshot().filter { it.call.sourceEpoch == epoch &&
            it.call.generation == sample.call.generation && it.call.original === sample.call.original }
        val edge = state.hlsScopes.edge(sample.call)
        val observedProducers = spans.filter { !it.input }.map { it.owner to it.session }.distinct()
        val producers = if (observedProducers.isEmpty() && edge != null) listOf(edge.owner to edge.session) else observedProducers
        if (producers.isEmpty()) return null
        val openSnapshot = state.hlsOpens.snapshot()
        var ownedCombined: HlsByteView? = null
        var success = false
        try {
        val actualOpens = openSnapshot.filter { it.sourceEpoch == epoch && (it.owner to it.session) in producers }
        val latestTime = actualOpens.filter { !it.failed }.maxOfOrNull { it.startedMs } ?: return null
        val open = actualOpens.filter { !it.failed && it.startedMs == latestTime }.singleOrNull() ?: return null
        val owner = open.owner to open.session
        val uri = open.effectiveUri ?: return null
        val inputs = spans.filter { it.input }
        if (inputs.isEmpty() && edge == null) return null
        val creation = state.hlsScopes.creationSnapshot().singleOrNull { it.sourceEpoch == epoch && it.generation == sample.call.generation } ?: return null
        val events = state.hlsLoadEvents.snapshot().filter { it.sourceEpoch == epoch && it.period == period }
        val starts = events.filter { it.kind == HlsObservedLoadEvents.Kind.START && isSubrange(it.info.dataSpec, open.request) &&
            it.media.trackFormat == creation.format && it.media.dataType == C.DATA_TYPE_MEDIA }
        val matchingStarts = if (edge == null) starts else starts.filter { it.info.loadTaskId == edge.taskId }
        val startGroup = matchingStarts.groupBy { it.info.loadTaskId }.values.singleOrNull() ?: return null
        val start = startGroup.first()
        // Equal original requests in another period cannot be joined by URI alone.
        val allEvents = state.hlsLoadEvents.snapshot().filter { it.sourceEpoch == epoch && it.kind == HlsObservedLoadEvents.Kind.START &&
            isSubrange(it.info.dataSpec, open.request) }
        if (edge == null && allEvents.map { it.info.loadTaskId }.distinct() != listOf(start.info.loadTaskId)) return null
        val combined = combineAttempts(state, epoch, sample.call.generation, start.info.dataSpec, open) ?: return null
        ownedCombined = combined.first.bytes
        if (inputs.any { span ->
                val at = try { Math.subtractExact(span.position, combined.first.request.position) } catch (_: ArithmeticException) { return@any true }
                at < 0 || at > combined.first.bytes.size || span.bytes.size.toLong() > combined.first.bytes.size - at ||
                    combined.first.bytes.read(at, span.bytes.size)?.contentEquals(span.bytes) != true
            } || spans.filter { !it.input }.any { span ->
                val attempt = actualOpens.singleOrNull { it.owner == span.owner && it.session == span.session } ?: return@any true
                val at = try { Math.subtractExact(span.position, attempt.retainedPosition) } catch (_: ArithmeticException) { return@any true }
                at < 0 || at > attempt.bytes.size || span.bytes.size.toLong() > attempt.bytes.size - at ||
                    attempt.bytes.read(at, span.bytes.size)?.contentEquals(span.bytes) != true
            }) return null
        if (events.any { it.info.loadTaskId == start.info.loadTaskId &&
                it.kind in setOf(HlsObservedLoadEvents.Kind.CANCEL, HlsObservedLoadEvents.Kind.ERROR) && it.info.elapsedRealtimeMs >= open.startedMs }) return null
        val master = state.hlsSnapshots.master()?.takeIf { it.first == epoch }?.second ?: return null
        val playlistUrls = (master.variants.filter { it.format == creation.format }.map { it.url } +
            master.audios.filter { it.format == creation.format }.mapNotNull { it.url }).distinct()
        val all = try { state.hlsSnapshots.snapshot().filter { it.sourceEpoch == epoch && it.playlist in playlistUrls }
            .flatMap { occurrence(it, start.info.dataSpec) } } catch (_: ArithmeticException) { return null }
        val keys = all.groupBy { listOf(it.playlist, it.sequence, it.part, it.discontinuity, it.init, it.durationUs) }
        val unit = keys.values.singleOrNull()?.maxByOrNull { it.revision } ?: return null
        val result = HlsSelectedLoadCandidate(epoch, period, start.info.loadTaskId, owner.first, owner.second, unit.playlist,
            unit.revision, unit.sequence, unit.part, unit.discontinuity, unit.init, sample.call.generation, sample.trackId, uri, sample, start.info.dataSpec, combined.second, combined.first)
        success = true
        return result
        } finally {
            openSnapshot.forEach { it.bytes.close() }
            if (!success) ownedCombined?.close()
        }
    }
}
