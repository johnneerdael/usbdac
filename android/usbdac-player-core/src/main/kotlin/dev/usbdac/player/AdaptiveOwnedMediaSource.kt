package dev.usbdac.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.exoplayer.source.WrappingMediaSource
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.Allocator
import java.util.IdentityHashMap

private data class HlsPendingCompaction(val call: HlsProducerScopes.Call, val task: Long,
    val owner: Long, val session: Long, val through: Long, val attempts: List<Pair<Long, Long>>)

private data class HlsPendingLoadCleanup(val sourceEpoch: Long, val task: Long, val generation: Long,
    val selected: HlsSelectedLoadCandidate, val input: androidx.media3.extractor.ExtractorInput,
    val lastMoof: Long, val lastSampleComplete: Boolean)

/** Exact source/period/stream authority; the child Media3 source retains loading and selection. */
@OptIn(UnstableApi::class)
internal class AdaptiveOwnedMediaSource(private val observedChild: MediaSource, private val evidence: AdaptiveManifestProvenance,
    private val sourceEpochAvailable: () -> Boolean) : WrappingMediaSource(observedChild) {
    @Volatile private var epoch = 0L
    private val periods = java.util.Collections.newSetFromMap(IdentityHashMap<Period, Boolean>())
    private var loadListener: androidx.media3.exoplayer.source.MediaSourceEventListener? = null
    override fun prepareSourceInternal() {
        epoch = if (sourceEpochAvailable()) evidence.beginEpoch() else { evidence.endEpoch(epoch); -1 }
        if (evidence.kind == "hls" && epoch >= 0) {
            val listener = evidence.hlsLoadEvents.listener(epoch)
            loadListener = listener
            observedChild.addEventListener(android.os.Handler(android.os.Looper.getMainLooper()), listener)
        }
        super.prepareSourceInternal()
    }
    override fun createPeriod(id: MediaSource.MediaPeriodId, allocator: Allocator, startPositionUs: Long): MediaPeriod =
        Period(super.createPeriod(id, allocator, startPositionUs), epoch, startPositionUs, id).also(periods::add)
    override fun onChildSourceInfoRefreshed(timeline: androidx.media3.common.Timeline) {
        evidence.timeline(epoch, timeline)
        super.onChildSourceInfoRefreshed(timeline)
    }
    override fun releasePeriod(mediaPeriod: MediaPeriod) {
        val period = mediaPeriod as Period; period.invalidate(); super.releasePeriod(period.child); periods.remove(period)
    }
    override fun releaseSourceInternal() {
        periods.toList().forEach { it.invalidate() }
        loadListener?.let(observedChild::removeEventListener); loadListener = null
        evidence.endEpoch(epoch); super.releaseSourceInternal()
    }
    private inner class Period(val child: MediaPeriod, private val sourceEpoch: Long, private val initialStartUs: Long,
        private val periodId: MediaSource.MediaPeriodId) : MediaPeriod by child {
        private val streams = java.util.Collections.newSetFromMap(IdentityHashMap<OwnedStream, Boolean>())
        @Volatile private var generation = 1L
        @Volatile private var closed = false
        fun invalidate() { closed = true; generation++; streams.forEach { it.invalidate() }; streams.clear() }
        override fun prepare(callback: MediaPeriod.Callback, positionUs: Long) {
            child.prepare(object : MediaPeriod.Callback {
                override fun onPrepared(mediaPeriod: MediaPeriod) = callback.onPrepared(this@Period)
                override fun onContinueLoadingRequested(source: MediaPeriod) = callback.onContinueLoadingRequested(this@Period)
            }, positionUs)
        }
        override fun selectTracks(selections: Array<out ExoTrackSelection?>, mayRetainStreamFlags: BooleanArray,
            result: Array<SampleStream?>, streamResetFlags: BooleanArray, positionUs: Long): Long {
            val old = IdentityHashMap<SampleStream, OwnedStream>()
            val children = Array<SampleStream?>(result.size) { i -> (result[i] as? OwnedStream)?.also { old[it.child] = it }?.child ?: result[i] }
            val actual = child.selectTracks(selections, mayRetainStreamFlags, children, streamResetFlags, positionUs)
            val next = java.util.Collections.newSetFromMap(IdentityHashMap<OwnedStream, Boolean>())
            for (i in result.indices) {
                val childStream = children[i]
                val selection = selections[i]
                val oldStream = childStream?.let { old[it] }
                val formats = selection?.let { track -> (0 until track.length()).map(track::getFormat) } ?: emptyList()
                val receipt = if (!closed && sourceEpoch == epoch && selection != null)
                    evidence.receipt(formats, periodId.periodUid) else null
                val wrapped = when {
                    childStream == null -> null
                    oldStream != null && !streamResetFlags[i] && selection != null && oldStream.currentReceipt(receipt, selection.trackGroup, formats) -> oldStream
                    receipt != null && selection != null -> OwnedStream(childStream, receipt, selection.trackGroup, formats,
                        sourceEpoch, generation, generation == 1L && initialStartUs >= 0 && positionUs == initialStartUs && actual == initialStartUs)
                    else -> null
                }
                result[i] = wrapped ?: childStream
                if (wrapped != null) next.add(wrapped)
            }
            streams.filter { it !in next }.forEach { it.invalidate() }
            streams.clear(); streams.addAll(next)
            return actual
        }
        override fun seekToUs(positionUs: Long): Long {
            generation++; streams.forEach { it.invalidate() }; return child.seekToUs(positionUs)
        }
        override fun readDiscontinuity(): Long {
            val result = child.readDiscontinuity()
            if (result != C.TIME_UNSET) { generation++; streams.forEach { it.invalidate() } }
            return result
        }
        private inner class OwnedStream(val child: SampleStream, private val receipt: EncodedSourceReceipt,
            private val group: androidx.media3.common.TrackGroup, private val selectedFormats: List<Format>, private val sourceEpoch: Long, private val periodGeneration: Long,
            private var initial: Boolean) : EncodedPcmOwnedStream, SampleStream by child {
            @Volatile private var valid = true
            private var emitted: Format? = null
            private var eac3Selection: AdaptiveManifestProvenance.Eac3Selection? = null
            private var eac3Unavailable = false
            private var eac3Proof: Eac3EncodedAccessUnitProof? = null
            private var eac3OwnedOrigin: Eac3OwnedOrigin? = null
            private var pendingEac3Sample: Triple<ByteArray, Long, Int>? = null
            private var hlsEac3Track: Pair<Long, Int>? = null
            private var hlsEac3NextOrdinal = 0L
            private var hlsLastTask: Long? = null
            private var hlsLastMoof = -1L
            private var hlsNextFragmentOrdinal = 0
            private var hlsPreviousMoofComplete = true
            private val hlsCompactions = ArrayList<HlsPendingCompaction>()
            private val hlsLoadCleanup = LinkedHashMap<Long, HlsPendingLoadCleanup>()
            private fun cleanupCompletedHlsLoads() {
                val iterator = hlsLoadCleanup.entries.iterator()
                while (iterator.hasNext()) {
                    val pending = iterator.next().value
                    if (!pending.lastSampleComplete || !evidence.hlsLoadEvents.completed(pending.sourceEpoch, pending.task) ||
                        evidence.hlsScopes.hasPendingSamples(pending.input)) continue
                    val opens = evidence.hlsOpens.snapshot()
                    try {
                        val selectedOpen = opens.singleOrNull { it.owner == pending.selected.owner && it.session == pending.selected.openSession &&
                            it.sourceEpoch == pending.sourceEpoch && it.closed && it.complete } ?: continue
                        val combined = HlsSelectedLoadJoin.combineAttempts(evidence, pending.sourceEpoch, pending.generation,
                            pending.selected.originalDataSpec, selectedOpen) ?: continue
                        try {
                            if (combined.second.any { id -> opens.none { it.owner == id.first && it.session == id.second && it.closed } }) continue
                            val boxes = evidence.hlsBoxes.scan(HlsResourceBoxReceipts.Key(pending.sourceEpoch, pending.task),
                                pending.selected.originalDataSpec.position, pending.selected.originalDataSpec.length, combined.first.bytes) ?: continue
                            val last = boxes.lastOrNull() ?: continue
                            val end = try { Math.addExact(pending.selected.originalDataSpec.position, combined.first.bytes.size) }
                                catch (_: ArithmeticException) { continue }
                            if (boxes.filter { it.type == "moof" }.maxOfOrNull { it.start } != pending.lastMoof ||
                                (last.end != Long.MAX_VALUE && last.end != end) ||
                                (pending.selected.originalDataSpec.length >= 0 && combined.first.bytes.size != pending.selected.originalDataSpec.length)) continue
                            val inputs = evidence.hlsScopes.inputsForAttempts(pending.sourceEpoch, pending.generation,
                                combined.second.map { longArrayOf(it.first, it.second) }.toTypedArray())
                            if (inputs.any { evidence.hlsScopes.hasPendingSamples(it) }) continue
                            inputs.forEach(evidence.hlsScopes::discardInputIfIdle)
                            evidence.hlsScopes.pruneGenerationIfIdle(pending.generation)
                            combined.second.forEach { (owner, session) -> evidence.hlsOpens.discard(owner, session) }
                            evidence.hlsBoxes.discardLoad(pending.sourceEpoch, pending.task)
                            evidence.hlsFragments.discardLoad(pending.sourceEpoch, pending.task)
                            evidence.hlsLoadEvents.discardLoad(pending.sourceEpoch, pending.task)
                            iterator.remove()
                        } finally { combined.first.bytes.close() }
                    } finally { opens.forEach { it.bytes.close() } }
                }
            }
            private fun compactProvenPrefixes() {
                val iterator = hlsCompactions.iterator()
                while (iterator.hasNext()) {
                    val pending = iterator.next()
                    if (runCatching { evidence.hlsScopes.sealInput(pending.call, pending.task, pending.owner, pending.session, pending.through) }.getOrDefault(false)) {
                        pending.attempts.forEach { (owner, session) -> evidence.hlsOpens.compactThrough(owner, session, pending.through) }
                        iterator.remove()
                    }
                }
            }
            @Volatile private var activeHlsBinding: Eac3SourceBinding? = null
            private fun hlsProof(bytes: ByteArray, timeUs: Long, flags: Int): Eac3EncodedAccessUnitProof? {
                compactProvenPrefixes(); cleanupCompletedHlsLoads()
                val samples = evidence.hlsScopes.sampleSnapshot().filter { it.call.sourceEpoch == sourceEpoch }
                val selectedTrack = hlsEac3Track
                val candidates = samples.filter { observed ->
                    (selectedTrack == null || (observed.call.generation == selectedTrack.first && observed.trackId == selectedTrack.second)) &&
                        observed.trackOrdinal == hlsEac3NextOrdinal && observed.timeUs == timeUs &&
                        ((observed.flags xor flags) and C.BUFFER_FLAG_KEY_FRAME) == 0 && observed.bytes.contentEquals(bytes)
                }.mapNotNull { observed -> HlsIsoSampleProof.prove(evidence, periodId, observed)?.let { observed to it } }
                val (observed, proof) = candidates.singleOrNull() ?: return null
                if (samples.count { it.call.generation == observed.call.generation && it.trackId == observed.trackId &&
                        it.timeUs == observed.timeUs && it.bytes.contentEquals(observed.bytes) } != 1) return null
                val config = proof.config; val selected = proof.selected; val init = selected.initMap ?: return null
                val sameTask = hlsLastTask == selected.loadTaskId
                if (!sameTask && hlsLastTask?.let { it in hlsLoadCleanup } == true) return null
                val sameMoof = sameTask && hlsLastMoof == proof.moofOffset
                if (sameMoof) {
                    if (proof.expected.ordinal != hlsNextFragmentOrdinal) return null
                } else if (!hlsPreviousMoofComplete || proof.expected.ordinal != 0 ||
                    (!sameTask && !proof.firstMoofForTrack) || (sameTask && proof.moofOffset <= hlsLastMoof)) return null
                if (config.timeScale !in 1..Int.MAX_VALUE.toLong()) return null
                val nextOrdinal = try { Math.addExact(hlsEac3NextOrdinal, 1) } catch (_: ArithmeticException) { return null }
                val pin = evidence.hlsLoadEvents.pin(sourceEpoch, periodId, selected.loadTaskId, selected.originalDataSpec, selected.open.startedMs) ?: return null
                val extractorGeneration = selected.extractorGeneration
                val binding = Eac3SourceBinding("HLS_FMP4", sourceEpoch, selected.loadTaskId, config.trackId, selected.trackId, config.entryIndex,
                    selected.owner, selected.openSession, selected.playlist, selected.snapshotRevision, selected.mediaSequence,
                    selected.partIndex, selected.discontinuity, init.uri, init.offset, init.length,
                    extractorGeneration, selected.effectiveUri, proof.expected.absoluteOffset, proof.expected.size,
                    observed.timeUs, observed.adjusterOffsetUs, periodId.periodUid,
                    live = { pin.valid && evidence.currentEpoch() == sourceEpoch && receipt.isCurrent() && evidence.hlsScopes.generationValid(extractorGeneration) },
                    retain = { evidence.hlsLoadEvents.retain(pin) }, release = { evidence.hlsLoadEvents.release(pin) })
                val encoded = Eac3EncodedAccessUnitProof(receipt.generation, receipt.representationIdentity, timeUs,
                    proof.expected.decodeTime, proof.expected.duration, config.timeScale.toInt(), config.sampleRate,
                    config.channelsMode, config.lfe, config.dependentFieldRaw, config.locations,
                    config.extension == AdaptiveEac3Initialization.Extension.JOC, config.trackId, config.entryIndex,
                    config.initializationDigest(), config.dec3(), HlsIsoSampleProof.digest(bytes), binding)
                val origin = Eac3OwnedOrigin.capture(encoded) ?: run { binding.releaseOutput(); return null }
                eac3OwnedOrigin?.cancel(); eac3OwnedOrigin = origin
                activeHlsBinding?.releaseOutput(); activeHlsBinding = binding
                hlsEac3Track = observed.call.generation to observed.trackId
                hlsEac3NextOrdinal = nextOrdinal
                hlsLastTask = selected.loadTaskId; hlsLastMoof = proof.moofOffset
                hlsNextFragmentOrdinal = proof.expected.ordinal + 1; hlsPreviousMoofComplete = proof.lastSampleInMoof
                evidence.hlsScopes.consumeSample(observed)
                if (hlsLoadCleanup.size < 128 || selected.loadTaskId in hlsLoadCleanup)
                    hlsLoadCleanup[selected.loadTaskId] = HlsPendingLoadCleanup(sourceEpoch, selected.loadTaskId,
                        selected.extractorGeneration, selected, observed.call.original, proof.moofOffset, proof.lastSampleInMoof)
                val provedEnd = try { Math.addExact(proof.expected.absoluteOffset, proof.expected.size.toLong()) }
                    catch (_: ArithmeticException) { -1L }
                if (provedEnd >= 0 && proof.initialization.configurations.size == 1) {
                    hlsCompactions.removeAll { it.call.original === observed.call.original && it.task == selected.loadTaskId && it.through <= provedEnd }
                    if (hlsCompactions.size < 64) hlsCompactions.add(HlsPendingCompaction(observed.call, selected.loadTaskId,
                        selected.owner, selected.openSession, provedEnd, selected.attempts.toList()))
                    compactProvenPrefixes()
                }
                cleanupCompletedHlsLoads()
                return encoded
            }
            fun invalidate() {
                valid = false; initial = false; eac3Proof = null; pendingEac3Sample = null
                activeHlsBinding?.releaseOutput(); activeHlsBinding = null
                eac3OwnedOrigin?.cancel(); eac3OwnedOrigin = null; hlsCompactions.clear(); hlsLoadCleanup.clear()
            }
            fun currentReceipt(other: EncodedSourceReceipt?, selectedGroup: androidx.media3.common.TrackGroup, formats: List<Format>): Boolean =
                valid && group === selectedGroup && selectedFormats == formats && other != null && receipt.generation == other.generation &&
                    receipt.representationIdentity == other.representationIdentity && receipt.isCurrent()
            private fun current(): Boolean = valid && !closed && sourceEpoch == epoch && periodGeneration == generation && receipt.isCurrent()
            override val encodedAuthority: EncodedSourceStreamAuthority = object : Eac3EncodedStreamAuthority {
                override val receipt = this@OwnedStream.receipt
                override fun captureInitialCheckpoint(stream: SampleStream): Eac3RestartCheckpoint? {
                    if (stream !== this@OwnedStream || !current() || !initial || initialStartUs < 0 ||
                        selectedFormats.size != 1 || selectedFormats.single().encoderDelay != 0 || selectedFormats.single().encoderPadding != 0 ||
                        selectedFormats.single().drmInitData != null || selectedFormats.single().cryptoType != C.CRYPTO_TYPE_NONE) return null
                    return Eac3RestartCheckpoint(sourceEpoch, periodGeneration, initialStartUs, periodId.periodUid, receipt) { current() }
                }
                override fun resolvePendingEac3AccessUnit(stream: SampleStream): Eac3EncodedAccessUnitProof? {
                    if (stream !== this@OwnedStream || !current() || eac3Unavailable) return null
                    val pending = pendingEac3Sample ?: return null
                    if (receipt.sourceKind == "hls") {
                        val proof = hlsProof(pending.first, pending.second, pending.third) ?: return null
                        pendingEac3Sample = null
                        return proof
                    }
                    val selection = eac3Selection ?: evidence.eac3Selection(selectedFormats, periodId.periodUid, receipt)
                        .also { eac3Selection = it } ?: return null
                    val observed = evidence.eac3Observations.consumeSelectedSample(selection.epoch, selection.owner, selection.representation,
                        selection.period, pending.second, pending.third, pending.first, true) ?: return null
                    val config = observed.source.configuration as? AdaptiveEac3Initialization.Configuration ?: return null
                    pendingEac3Sample = null
                    return Eac3EncodedAccessUnitProof(receipt.generation, receipt.representationIdentity, pending.second,
                        observed.source.expected.pts, observed.source.expected.duration, observed.source.expected.timeScale,
                        config.sampleRate, config.channelsMode, config.lfe, config.dependentFieldRaw, config.locations,
                        config.extension == AdaptiveEac3Initialization.Extension.JOC, config.trackId, config.entryIndex, config.initializationDigest(),
                        config.dec3(), observed.source.hash.copyOf())
                }
                override fun consumedEac3Origin(stream: SampleStream): Eac3OwnedOrigin? =
                    if (stream === this@OwnedStream) eac3OwnedOrigin.also { eac3OwnedOrigin = null } else null
                override fun consumedEac3AccessUnit(stream: SampleStream): Eac3EncodedAccessUnitProof? {
                    if (stream !== this@OwnedStream || !current() || eac3Unavailable ||
                        (receipt.sourceKind != "hls" && (eac3Selection?.owner as? AdaptiveEac3ObservationStore.ChunkSourceOwner)?.isLive() != true)) return null
                    return eac3Proof.also { eac3Proof = null }
                }
                override fun ownsStream(stream: SampleStream) = stream === this@OwnedStream && current()
                override fun ownsInitialPosition(stream: SampleStream) = stream === this@OwnedStream && initial && current()
                override fun hasRequiredPreroll(format: Format): Boolean = current() && format.drmInitData == null &&
                    format.cryptoType == C.CRYPTO_TYPE_NONE && selectedFormats.any { it.sampleMimeType == null || format.sampleMimeType == it.sampleMimeType } &&
                    format.sampleMimeType in setOf("audio/ac3", "audio/eac3", "audio/eac3-joc") && format.encoderDelay == 0 && format.encoderPadding == 0
            }
            override fun readData(holder: FormatHolder, buffer: DecoderInputBuffer, readFlags: Int): Int {
                val before = buffer.data?.position() ?: 0
                val result = child.readData(holder, buffer, readFlags)
                if (result == C.RESULT_FORMAT_READ) {
                    val format = holder.format
                    if (holder.drmSession != null || format == null || format.drmInitData != null || format.cryptoType != C.CRYPTO_TYPE_NONE ||
                        selectedFormats.none { it.sampleMimeType == null || format.sampleMimeType == it.sampleMimeType } || (emitted != null && emitted != format)) invalidate() else emitted = format
                } else if (result == C.RESULT_BUFFER_READ && !buffer.isEndOfStream) {
                    if (buffer.isEncrypted || buffer.waitingForKeys || buffer.hasSupplementalData()) invalidate()
                    if (readFlags and SampleStream.FLAG_PEEK == 0) {
                        if (emitted?.sampleMimeType in setOf("audio/eac3", "audio/eac3-joc") && current() && !eac3Unavailable) {
                            val selection = if (receipt.sourceKind == "hls") null else
                                eac3Selection ?: evidence.eac3Selection(selectedFormats, periodId.periodUid, receipt).also { eac3Selection = it }
                            val data = buffer.data
                            val end = data?.position() ?: -1
                            val bytes = if (readFlags and SampleStream.FLAG_OMIT_SAMPLE_DATA == 0 && data != null && before in 0..end && end - before <= 1024 * 1024)
                                ByteArray(end - before).also { data.duplicate().apply { position(before); limit(end); get(it) } } else null
                            val sourceFlags = if (buffer.isKeyFrame) C.BUFFER_FLAG_KEY_FRAME else 0
                            val hls = if (receipt.sourceKind == "hls" && bytes != null) hlsProof(bytes, buffer.timeUs, sourceFlags) else null
                            val observed = if (selection != null && bytes != null)
                                evidence.eac3Observations.consumeSelectedSample(selection.epoch, selection.owner, selection.representation,
                                    selection.period, buffer.timeUs, sourceFlags, bytes, true) else null
                            val config = observed?.source?.configuration as? AdaptiveEac3Initialization.Configuration
                            if (eac3Proof != null || pendingEac3Sample != null || bytes == null || bytes.size > 221184) {
                                eac3Unavailable = true; eac3Proof = null; pendingEac3Sample = null
                            } else if (hls != null) {
                                eac3Proof = hls
                            } else if (observed == null) {
                                pendingEac3Sample = Triple(bytes, buffer.timeUs, sourceFlags)
                            } else if (config == null) {
                                eac3Unavailable = true
                            } else eac3Proof = Eac3EncodedAccessUnitProof(receipt.generation, receipt.representationIdentity,
                                buffer.timeUs, observed.source.expected.pts, observed.source.expected.duration, observed.source.expected.timeScale,
                                config.sampleRate, config.channelsMode, config.lfe, config.dependentFieldRaw, config.locations,
                                config.extension == AdaptiveEac3Initialization.Extension.JOC, config.trackId, config.entryIndex, config.initializationDigest(),
                                config.dec3(), observed.source.hash.copyOf())
                        }
                        initial = false
                    }
                }
                return result
            }
            override fun skipData(positionUs: Long): Int { val skipped = child.skipData(positionUs); if (skipped > 0) invalidate(); return skipped }
        }
    }
}
