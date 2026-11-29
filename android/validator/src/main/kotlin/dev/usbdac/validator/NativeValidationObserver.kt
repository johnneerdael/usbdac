package dev.usbdac.validator

import dev.usbdac.media3.NativePcmBlockKey
import dev.usbdac.media3.NativePcmDescriptor
import dev.usbdac.media3.NativePcmEvent
import dev.usbdac.media3.NativePcmObservationChannel
import dev.usbdac.media3.NativePcmNumericKind
import dev.usbdac.media3.NativePcmSpanKind
import dev.usbdac.media3.NativePcmOccurrence
import dev.usbdac.player.NativePresentationWitness
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Worker-owned comparisons; application-looper reads immutable snapshots, never the comparator lock. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class NativeValidationObserver(private val reference: ReferenceCorpus.Case, val channel: NativePcmObservationChannel,
    private val mixedReferences: Map<Int, ReferenceCorpus.Case>? = null, private val stockWindowIndex: Int? = null,
    private val compareExact: Boolean = true) {
    data class EpochSummary(val occurrence: NativePcmOccurrence, val firstFrame: Long?, val normalizedFrames: Long,
        val acceptedFrames: Long, val nextFrame: Long?, val eos: Boolean, val error: String?, val blocks: Int,
        val normalizedSha256: String, val acceptedSha256: String, val firstAcceptedOrder: Long?, val lastAcceptedOrder: Long?,
        val verifiedGroups: List<Pair<Long, Int>>, val energyCounts: List<Long>, val energyPeaks: List<Double>,
        val energyError: String?, val hostRenderMismatch: Boolean, val handoffMismatch: Boolean)
    private data class SourceSummary(val occurrence: NativePcmOccurrence, val retired: Boolean, val activeDecoders: Int,
        val retirementFailed: Boolean, val events: List<Pair<String, String>>)
    private data class Snapshot(val epochs: List<EpochSummary> = emptyList(), val sourceCount: Int = 0,
        val sourcesRetired: Boolean = false, val unretiredBlocks: Int = 0, val failure: String? = null,
        val descriptors: Map<NativePcmOccurrence, NativePcmDescriptor> = emptyMap(), val sources: List<SourceSummary> = emptyList())
    private data class Block(var accepted: Int = 0, val normalized: ByteArray? = null)
    private class Epoch(val occurrence: NativePcmOccurrence) {
        var first: Long? = null; var next: Long? = null; var normalized = 0L; var accepted = 0L
        var sequence = 0L; var eos = false; var error: String? = null; var blockCount = 0
        var firstAcceptedOrder: Long? = null; var lastAcceptedOrder: Long? = null
        val blocks = linkedMapOf<NativePcmBlockKey, Block>()
        val verifiedGroups = linkedSetOf<Pair<Long, Int>>()
        var energyCounts: LongArray? = null; var energyPeaks: DoubleArray? = null
        var energyError: String? = null; var hostRenderMismatch = false; var handoffMismatch = false
        val normalizedDigest: MessageDigest = MessageDigest.getInstance("SHA-256")
        val acceptedDigest: MessageDigest = MessageDigest.getInstance("SHA-256")
    }
    private class SourceState(var retired: Boolean = false, var activeDecoders: Int = 0, var retirementFailed: Boolean = false,
        val events: MutableList<Pair<String, String>> = mutableListOf())
    private data class Witness(val phase: String, val value: NativePresentationWitness)
    private val epochs = linkedMapOf<NativePcmOccurrence, Epoch>() // Full period, track, revision and seek generation.
    private val descriptors = mutableMapOf<NativePcmOccurrence, NativePcmDescriptor>()
    private val sourceStates = linkedMapOf<NativePcmOccurrence, SourceState>()
    private val snapshot = AtomicReference(Snapshot())
    private val witnessLock = Any()
    private val readAheadPair = AtomicReference<Pair<NativePcmOccurrence, NativePcmOccurrence>?>(null)
    private val witnesses = linkedSetOf<Witness>()
    private val stopping = AtomicBoolean(false)
    private var retainedNormalizedBytes = 0
    @Volatile private var failure: String? = null
    private val thread = Thread(::consume, "usbdac-validator-native-reference").apply { isDaemon = true; start() }

    fun witness(phase: String, witness: NativePresentationWitness) {
        if ((witness.currentPeriodId == null || !witness.periodMappedToCurrentWindow) &&
            (witness.readingPeriodId == null || !witness.readingPeriodMappedToWindow)) return
        synchronized(witnessLock) {
            if (witnesses.size >= 4096) { failure = "Presentation witness limit"; channel.fail(failure!!); return }
            witnesses += Witness(phase, witness)
        }
    }
    private fun base(occurrence: NativePcmOccurrence) = occurrence.copy(trackId = null, seekGeneration = 0, descriptorRevision = 0)
    private fun epoch(occurrence: NativePcmOccurrence): Epoch {
        if (occurrence.trackId.isNullOrBlank()) throw IllegalStateException("Native block lacks track identity")
        if (occurrence !in epochs && epochs.size >= 8192) throw IllegalStateException("Native epoch limit")
        return epochs.getOrPut(occurrence) { Epoch(occurrence) }
    }
    private fun mark(epoch: Epoch, message: String) { if (epoch.error == null) epoch.error = message }
    private fun windowFor(occurrence: NativePcmOccurrence): Int? = synchronized(witnessLock) {
        val indexes = witnesses.asSequence().filter { it.phase == "mixed" }.flatMap { witness -> sequence {
            if (witness.value.matches(occurrence)) yield(witness.value.currentWindowIndex)
            if (witness.value.matchesReading(occurrence)) yield(witness.value.readingWindowIndex)
        } }.filter { it >= 0 }.toSet()
        indexes.singleOrNull()
    }
    private fun referenceFor(occurrence: NativePcmOccurrence): ReferenceCorpus.Case? =
        mixedReferences?.let { refs -> windowFor(occurrence)?.let(refs::get) } ?: if (mixedReferences == null) reference else null
    private fun compare(reference: ReferenceCorpus.Case, data: ByteBuffer, startFrame: Long, frames: Int): Boolean {
        if (startFrame < 0 || frames < 0 || startFrame > reference.frames.toLong() || frames.toLong() > reference.frames.toLong() - startFrame) return false
        val view = data.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        if (view.remaining().toLong() != frames.toLong() * reference.channels * 4) return false
        repeat(frames) { offset -> repeat(reference.channels) { channel ->
            val actual = view.int
            if (compareExact && !(reference.renderedTracker && reference.expectedPcm == null) && actual != reference.sample((startFrame + offset).toInt(), channel)) return false
        } }
        return true
    }
    private fun recordEnergy(epoch: Epoch, reference: ReferenceCorpus.Case, key: NativePcmBlockKey, data: ByteBuffer) {
        if (!reference.renderedTracker) return
        val counts = epoch.energyCounts ?: LongArray(reference.energyWindows.size).also { epoch.energyCounts = it }
        val peaks = epoch.energyPeaks ?: DoubleArray(reference.energyWindows.size * reference.channels).also { epoch.energyPeaks = it }
        val view = data.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        repeat(key.frameCount) { index ->
            val frame = key.sourceFrameStart + index
            val leftValue = Float.fromBits(view.int); val rightValue = Float.fromBits(view.int)
            if (!leftValue.isFinite() || !rightValue.isFinite()) epoch.energyError = "Non-finite tracker render"
            val left = if (leftValue.isFinite()) kotlin.math.abs(leftValue.toDouble()) else 0.0
            val right = if (rightValue.isFinite()) kotlin.math.abs(rightValue.toDouble()) else 0.0
            reference.energyWindows.forEachIndexed { i, window ->
                if (frame >= window.startFrame && frame < window.endFrame) {
                    counts[i]++; peaks[i * 2] = maxOf(peaks[i * 2], left); peaks[i * 2 + 1] = maxOf(peaks[i * 2 + 1], right)
                }
            }
        }
    }
    private fun verifyEnergy(epoch: Epoch, reference: ReferenceCorpus.Case) {
        if (!reference.renderedTracker) return
        val start = epoch.first ?: return; val end = epoch.next ?: return
        val counts = epoch.energyCounts ?: run { epoch.energyError = "Missing tracker energy evidence"; return }
        val peaks = epoch.energyPeaks ?: run { epoch.energyError = "Missing tracker energy evidence"; return }
        reference.energyWindows.forEachIndexed { i, window ->
            val left = peaks[i * 2]; val right = peaks[i * 2 + 1]
            val laneValid = when (window.expected) {
                ReferenceCorpus.EnergyExpectation.LEFT_DOMINANT -> left >= 0.0001 && left > right * 1.5
                ReferenceCorpus.EnergyExpectation.RIGHT_DOMINANT -> right >= 0.0001 && right > left * 1.5
                ReferenceCorpus.EnergyExpectation.SILENCE -> left <= 0.00001 && right <= 0.00001
            }
            if (window.startFrame >= start && window.endFrame <= end && (counts[i] != (window.endFrame - window.startFrame).toLong() || !laneValid))
                epoch.energyError = "Tracker independent stereo energy window mismatch"
        }
    }
    private fun process(event: NativePcmEvent) {
        when (event) {
            is NativePcmEvent.Source -> {
                val source = sourceStates.getOrPut(base(event.occurrence)) { SourceState() }
                if (source.events.size >= 64) throw IllegalStateException("Source event history limit")
                // Source diagnostics can originate from I/O exceptions; never persist paths or grants.
                val detail = if (event.detail.contains('/') || event.detail.contains('\\') || event.detail.contains("://")) "[redacted]" else event.detail.take(256)
                source.events += event.state to detail
                when (event.state) {
                    "source_retired" -> source.retired = true
                    "decoder_requested" -> source.activeDecoders++
                    "decoder_retired" -> if (source.activeDecoders > 0) source.activeDecoders-- else { source.retirementFailed = true; failure = "Unexpected decoder retirement" }
                    "source_retirement_failed", "decoder_retirement_failed" -> source.retirementFailed = true
                }
                if (event.state == "source_retirement_failed" || event.state == "decoder_retirement_failed" ||
                    event.state == "native_failed" || event.state == "preparation_failed") failure = "${event.state}: $detail"
                if (event.state == "UNQUALIFIED" || (event.state == "STOCK" &&
                    (mixedReferences == null || windowFor(event.occurrence) != stockWindowIndex)))
                    failure = "native_backend_mismatch: $detail"
            }
            is NativePcmEvent.Descriptor -> {
                if (descriptors.put(event.occurrence, event.descriptor) != null) throw IllegalStateException("Duplicate descriptor revision")
                val reference = checkNotNull(referenceFor(event.occurrence))
                val d = event.descriptor
                val expectedKind = if (reference.numericKind == ReferenceCorpus.NumericKind.IEEE_FLOAT32) NativePcmNumericKind.IEEE_FLOAT32 else NativePcmNumericKind.SIGNED_MSB_INT32
                val wavPack = reference.codec == "WavPack"
                val expectedLayout = if (wavPack) "wavpack_channel_identities" else if (reference.renderedTracker) "engine_stereo_fl_fr" else "UNKNOWN_COUNT_ONLY"
                val mode = d.nativeMode
                if (d.codec != reference.codec || d.container != reference.container || d.sourceValidBits != reference.sourceValidBits ||
                    d.storageBits != 32 || d.numericKind != expectedKind || d.normalizationApplied || d.channelLayoutEvidence != expectedLayout || d.sampleRate != reference.sampleRate || d.channels != reference.channels ||
                    (if (reference.renderedTracker) d.validFrames != null else d.validFrames != reference.frames.toLong()) ||
                    (reference.renderedTracker && (d.origin != "OPENMPT" || d.sourcePrecisionBits != null || d.lengthAccuracy != "UNKNOWN_OR_ESTIMATE" ||
                        d.renderFrameLimit != 1_440_000L || d.engineVersion != "0.8.10" || d.settingsIdentity != (reference.trackerSettingsIdentity ?: OpenMptCorpus.SETTINGS) || d.seekMethod != "RECREATE_REPLAY" ||
                        d.fidelity != "rendered" || d.floatNormExp != null || d.channelIdentities != listOf(1, 2) ||
                        d.sourceTracks != 4 || d.sourceSampleCount != 2 || d.sourceTitle != reference.trackerTitle)) ||
                    (d.container == "CAF" && (d.nominalTailFrames != reference.nominalTailFrames || d.trimOwner != "CAF_VALID_INTERVAL")) ||
                    (wavPack && (d.backendId != "libwavpack-5.9.0-pcm" || d.fidelity != reference.fidelity ||
                        d.associationId != (reference.wavPackExpectedAssociationId ?: reference.wavPackAssociation?.associationId ?: reference.wavPackPlanId) || mode == null ||
                        (reference.fidelity != "hybrid_without_correction" && (mode and 2) == 0) ||
                        ((mode and 4) != 0) != (reference.fidelity != "pure_lossless") ||
                        (reference.fidelity == "hybrid_corrected" && (mode and 1) == 0) ||
                        (reference.fidelity == "hybrid_without_correction" && ((mode and 1) != 0 || (mode and 2) != 0)) ||
                        ((mode and 8) != 0) != (expectedKind == NativePcmNumericKind.IEEE_FLOAT32) ||
                        (expectedKind == NativePcmNumericKind.IEEE_FLOAT32 && d.floatNormExp == null) || d.channelIdentities != listOf(1, 2))))
                    failure = "Native descriptor does not match canonical reference"
            }
            is NativePcmEvent.Normalized -> {
                val key = event.key; val e = epoch(key.occurrence); val reference = checkNotNull(referenceFor(key.occurrence))
                if (descriptors[key.occurrence] == null) mark(e, "Missing occurrence/track/revision/epoch descriptor")
                if (key.sequence != e.sequence || key.sourceValidBits != reference.sourceValidBits || key.channels != reference.channels || key.sampleRate != reference.sampleRate)
                    mark(e, "Invalid block sequence or geometry")
                val expectedKind = if (reference.numericKind == ReferenceCorpus.NumericKind.IEEE_FLOAT32) NativePcmNumericKind.IEEE_FLOAT32 else NativePcmNumericKind.SIGNED_MSB_INT32
                if (key.numericKind != expectedKind) mark(e, "Numeric kind mismatch")
                val groupStart = key.verifiedGroupStart
                val groupFrames = key.verifiedGroupFrames
                if (reference.codec == "WavPack" && (groupStart == null || groupFrames != 512 ||
                    key.spanKind != NativePcmSpanKind.VERIFIED_CODING_GROUP ||
                    groupStart % 512L != 0L || key.sourceFrameStart < groupStart ||
                    key.sourceFrameStart + key.frameCount > groupStart + 512L)) mark(e, "Missing complete verified coding group")
                if (reference.renderedTracker && (key.spanKind != NativePcmSpanKind.RENDERED_ENGINE_SPAN || key.renderedSpanStart == null ||
                    key.renderedSpanFrames == null || key.verifiedGroupStart != null)) mark(e, "Missing rendered engine span")
                if (groupStart != null && groupFrames != null) e.verifiedGroups += groupStart to groupFrames
                if (e.next != null && e.next != key.sourceFrameStart) mark(e, "Normalized interval discontinuity")
                if (!compare(reference, event.pcm, key.sourceFrameStart, key.frameCount)) {
                    if (reference.renderedTracker) e.hostRenderMismatch = true else mark(e, "Normalized reference mismatch")
                }
                recordEnergy(e, reference, key, event.pcm)
                val retained = if (reference.renderedTracker) ByteArray(event.pcm.remaining()).also { event.pcm.duplicate().get(it) } else null
                if (retained != null) { retainedNormalizedBytes += retained.size; if (retainedNormalizedBytes > 4 * 1024 * 1024) throw IllegalStateException("Rendered comparison backlog limit") }
                if (e.blocks.size >= 4096 || e.blocks.put(key, Block(normalized = retained)) != null) mark(e, "Duplicate or excessive active block")
                e.normalizedDigest.update(event.pcm.duplicate()); e.sequence++; e.blockCount++
                if (e.first == null) e.first = key.sourceFrameStart
                e.normalized = Math.addExact(e.normalized, key.frameCount.toLong()); e.next = Math.addExact(key.sourceFrameStart, key.frameCount.toLong())
            }
            is NativePcmEvent.Accepted -> {
                val key = event.key; val e = epoch(key.occurrence); val block = e.blocks[key]; val reference = checkNotNull(referenceFor(key.occurrence))
                if (block == null) mark(e, "Accepted slice has no active normalized block")
                else {
                    if (event.firstFrame != Math.addExact(key.sourceFrameStart, block.accepted.toLong()) || event.acceptedFrames !in 0..event.attemptedFrames ||
                        event.acceptedFrames > key.frameCount - block.accepted) mark(e, "Accepted slice attribution mismatch")
                    if (!compare(reference, event.pcm, event.firstFrame, event.acceptedFrames)) {
                        if (reference.renderedTracker) e.hostRenderMismatch = true else mark(e, "Accepted reference mismatch")
                    }
                    block.normalized?.let { expected ->
                        val offset = block.accepted * key.channels * 4; val actual = event.pcm.duplicate()
                        if (offset < 0 || actual.remaining() > expected.size - offset) e.handoffMismatch = true
                        else { var i = offset; while (actual.hasRemaining()) if (actual.get() != expected[i++]) { e.handoffMismatch = true; break } }
                    }
                    e.acceptedDigest.update(event.pcm.duplicate()); block.accepted += event.acceptedFrames; e.accepted = Math.addExact(e.accepted, event.acceptedFrames.toLong())
                    if (event.acceptedFrames > 0) { if (e.firstAcceptedOrder == null) e.firstAcceptedOrder = event.id; e.lastAcceptedOrder = event.id }
                }
            }
            is NativePcmEvent.Retired -> {
                val e = epoch(event.key.occurrence); val block = e.blocks.remove(event.key)
                block?.normalized?.let { retainedNormalizedBytes -= it.size }
                if (block == null || !event.acceptanceCertain || event.acceptedFrames != block.accepted)
                    mark(e, "Invalid or uncertain output retirement")
                else if (event.reason == "consumed" && (event.stagedFrames != event.key.frameCount || event.acceptedFrames != event.key.frameCount || event.discardedFrames != 0))
                    mark(e, "Incomplete consumed block")
            }
            is NativePcmEvent.Eos -> {
                val e = epoch(event.occurrence)
                verifyEnergy(e, checkNotNull(referenceFor(event.occurrence)))
                if (e.eos || event.emittedFrames != e.normalized || e.blocks.isNotEmpty() || e.accepted != e.normalized)
                    mark(e, "Incomplete native EOS accounting")
                e.eos = true
            }
        }
        publish()
    }
    private fun digest(value: MessageDigest): String = (value.clone() as MessageDigest).digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun publish() {
        snapshot.set(Snapshot(epochs.values.map { e -> EpochSummary(e.occurrence, e.first, e.normalized, e.accepted, e.next,
            e.eos, e.error, e.blockCount, digest(e.normalizedDigest), digest(e.acceptedDigest), e.firstAcceptedOrder, e.lastAcceptedOrder, e.verifiedGroups.toList(),
            e.energyCounts?.toList() ?: emptyList(), e.energyPeaks?.toList() ?: emptyList(), e.energyError, e.hostRenderMismatch, e.handoffMismatch) }, sourceStates.size,
            sourceStates.isNotEmpty() && sourceStates.values.all { it.retired && it.activeDecoders == 0 && !it.retirementFailed },
            epochs.values.sumOf { it.blocks.size }, failure, descriptors.toMap(),
            sourceStates.map { (identity, state) -> SourceSummary(identity, state.retired, state.activeDecoders, state.retirementFailed, state.events.toList()) }))
    }
    private fun consume() {
        try {
            // One FIFO per source occurrence: unresolved read-ahead must not block
            // current playback. Event IDs preserve original acceptance order globally.
            val deferred = linkedMapOf<String, ArrayDeque<NativePcmEvent>>()
            fun occurrence(event: NativePcmEvent): NativePcmOccurrence = when (event) {
                is NativePcmEvent.Source -> event.occurrence
                is NativePcmEvent.Descriptor -> event.occurrence
                is NativePcmEvent.Eos -> event.occurrence
                is NativePcmEvent.Normalized -> event.key.occurrence
                is NativePcmEvent.Accepted -> event.key.occurrence
                is NativePcmEvent.Retired -> event.key.occurrence
            }
            fun ready(event: NativePcmEvent): Boolean = when (event) {
                is NativePcmEvent.Source -> event.state != "STOCK" || mixedReferences == null || windowFor(event.occurrence) != null
                else -> referenceFor(occurrence(event)) != null
            }
            while (!stopping.get() || !channel.isDrained()) {
                channel.awaitEvent(50)?.let { event -> deferred.getOrPut(occurrence(event).occurrenceToken) { ArrayDeque() }.addLast(event) }
                if (deferred.values.sumOf { it.size } > 512) throw IllegalStateException("Unmapped mixed observation limit")
                val iterator = deferred.iterator()
                while (iterator.hasNext()) {
                    val queue = iterator.next().value
                    while (queue.isNotEmpty() && ready(queue.first())) {
                        val event = queue.removeFirst()
                        try { process(event) } finally { channel.acknowledge(event) }
                    }
                    if (queue.isEmpty()) iterator.remove()
                }
                if (stopping.get() && deferred.isNotEmpty() && deferred.values.none { it.isNotEmpty() && ready(it.first()) }) {
                    failure = "Unmapped mixed observation at retirement"
                    deferred.values.forEach { queue -> while (queue.isNotEmpty()) channel.acknowledge(queue.removeFirst()) }
                    deferred.clear(); channel.fail(failure!!); publish()
                }
            }
        } catch (error: Throwable) { failure = "Observer failure: ${error.message ?: error.javaClass.simpleName}"; channel.fail(failure!!); publish() }
    }
    fun summary(): List<EpochSummary> = snapshot.get().epochs
    fun descriptor(occurrence: NativePcmOccurrence): NativePcmDescriptor? = snapshot.get().descriptors[occurrence]
    fun exactEpoch(epoch: EpochSummary, startFrame: Int, expected: ReferenceCorpus.Case = reference): Boolean =
        epoch.eos && epoch.error == null && epoch.energyError == null && !epoch.hostRenderMismatch && !epoch.handoffMismatch && epoch.firstFrame == startFrame.toLong() && epoch.nextFrame == expected.frames.toLong() &&
            epoch.normalizedFrames == (expected.frames - startFrame).toLong() && epoch.acceptedFrames == epoch.normalizedFrames && epoch.blocks > 0
    fun unique(phase: String, index: Int, predicate: (EpochSummary) -> Boolean): EpochSummary? =
        summary().filter { matched(phase, index, it.occurrence) && predicate(it) }.singleOrNull()
    fun evidence(): org.json.JSONObject {
        val current = snapshot.get()
        val entries = org.json.JSONArray(current.epochs.map { item ->
            val id = item.occurrence.periodId
            val descriptor = current.descriptors[item.occurrence]
            org.json.JSONObject().put("occurrence_token", item.occurrence.occurrenceToken)
                .put("queue_occurrence_token", item.occurrence.queueOccurrenceToken).put("period_uid", id.periodUid.toString())
                .put("window_sequence", id.windowSequenceNumber).put("ad_group", id.adGroupIndex).put("ad_index", id.adIndexInAdGroup)
                .put("next_ad_group", id.nextAdGroupIndex).put("track_id", item.occurrence.trackId)
                .put("seek_generation", item.occurrence.seekGeneration).put("descriptor_revision", item.occurrence.descriptorRevision)
                .put("source_valid_bits", descriptor?.sourceValidBits).put("storage_bits", descriptor?.storageBits)
                .put("codec", descriptor?.codec).put("container", descriptor?.container).put("trim_owner", descriptor?.trimOwner)
                .put("channel_layout_evidence", descriptor?.channelLayoutEvidence).put("numeric_kind", descriptor?.numericKind?.name)
                .put("backend_id", descriptor?.backendId).put("native_mode", descriptor?.nativeMode).put("fidelity", descriptor?.fidelity)
                .put("origin", descriptor?.origin).put("source_precision_bits", descriptor?.sourcePrecisionBits ?: org.json.JSONObject.NULL)
                .put("length_accuracy", descriptor?.lengthAccuracy).put("render_frame_limit", descriptor?.renderFrameLimit)
                .put("estimated_duration_us", descriptor?.estimatedDurationUs).put("engine_version", descriptor?.engineVersion)
                .put("settings_identity", descriptor?.settingsIdentity).put("seek_method", descriptor?.seekMethod)
                .put("source_tracks", descriptor?.sourceTracks).put("source_samples", descriptor?.sourceSampleCount)
                .put("source_title", if (referenceFor(item.occurrence)?.renderedTracker == true) descriptor?.sourceTitle else null)
                .put("independent_energy_counts", org.json.JSONArray(item.energyCounts))
                .put("independent_energy_peaks", org.json.JSONArray(item.energyPeaks))
                .put("independent_energy_error", item.energyError ?: org.json.JSONObject.NULL)
                .put("same_lineage_host_render_mismatch", item.hostRenderMismatch)
                .put("rendered_handoff_mismatch", item.handoffMismatch)
                .put("association_id", descriptor?.associationId)
                .put("float_norm_exp", descriptor?.floatNormExp).put("normalization_applied", descriptor?.normalizationApplied)
                .put("channel_identities", org.json.JSONArray(descriptor?.channelIdentities ?: emptyList<Int>()))
                .put("valid_frames", descriptor?.validFrames ?: org.json.JSONObject.NULL).put("nominal_tail_frames", descriptor?.nominalTailFrames)
                .put("first_frame", item.firstFrame).put("next_frame", item.nextFrame).put("normalized_frames", item.normalizedFrames)
                .put("accepted_frames", item.acceptedFrames).put("normalized_sha256", item.normalizedSha256)
                .put("accepted_sha256", item.acceptedSha256).put("blocks", item.blocks).put("eos", item.eos)
                .put("first_accepted_order", item.firstAcceptedOrder).put("last_accepted_order", item.lastAcceptedOrder)
                .put("verified_groups", org.json.JSONArray(item.verifiedGroups.map { (start, frames) -> org.json.JSONObject().put("start", start).put("frames", frames) })).put("error", item.error)
        })
        val sources = org.json.JSONArray(current.sources.map { source ->
            val id = source.occurrence.periodId
            org.json.JSONObject().put("occurrence_token", source.occurrence.occurrenceToken).put("queue_occurrence_token", source.occurrence.queueOccurrenceToken)
                .put("local_period_uid", id.periodUid.toString()).put("window_sequence", id.windowSequenceNumber)
                .put("ad_group", id.adGroupIndex).put("ad_index", id.adIndexInAdGroup).put("next_ad_group", id.nextAdGroupIndex)
                .put("retired", source.retired).put("active_decoders", source.activeDecoders).put("retirement_failed", source.retirementFailed)
                .put("events", org.json.JSONArray(source.events.map { (state, detail) -> org.json.JSONObject().put("state", state).put("detail", detail) }))
        })
        val presentation = synchronized(witnessLock) { witnesses.toList() }
        val witnessJson = org.json.JSONArray(presentation.map { item ->
            org.json.JSONObject().put("phase", item.phase).put("current_window", item.value.currentWindowIndex)
                .put("current_sequence", item.value.currentPeriodId?.windowSequenceNumber ?: org.json.JSONObject.NULL)
                .put("current_uid_mapped", item.value.periodMappedToCurrentWindow).put("position_ms", item.value.positionMs)
                .put("reading_window", item.value.readingWindowIndex).put("reading_sequence", item.value.readingPeriodId?.windowSequenceNumber ?: org.json.JSONObject.NULL)
                .put("reading_uid_mapped", item.value.readingPeriodMappedToWindow).put("reason", item.value.reason)
                .put("play_when_ready", item.value.playWhenReady ?: org.json.JSONObject.NULL).put("is_playing", item.value.isPlaying ?: org.json.JSONObject.NULL)
        })
        return org.json.JSONObject().put("comparison_policy", if (compareExact) "exact_raw_words" else "unavailable_lossy_reference").put("observer_token", channel.observerToken).put("source_count", current.sourceCount)
            .put("source_retirements_complete", current.sourcesRetired).put("unretired_blocks", current.unretiredBlocks).put("observer_drained", channel.isDrained())
            .put("failure", failure()).put("sources", sources).put("presentation_witnesses", witnessJson).put("epochs", entries)
    }
    fun sourceRetirementsComplete(): Boolean = snapshot.get().let { it.sourcesRetired && it.unretiredBlocks == 0 } && channel.isDrained()
    fun noSourceWasCreated(): Boolean = snapshot.get().sourceCount == 0 && channel.isDrained()
    fun failure(): String? = failure ?: snapshot.get().failure ?: channel.failure()
    fun matched(phase: String, index: Int, occurrence: NativePcmOccurrence): Boolean = synchronized(witnessLock) {
        witnesses.any { it.phase == phase && it.value.currentWindowIndex == index && it.value.matches(occurrence) }
    }
    fun hasReadAheadWitness(phase: String = "playlist"): Boolean {
        val sources = snapshot.get().sources.map { it.occurrence }
        val pair = synchronized(witnessLock) {
            var match: Pair<NativePcmOccurrence, NativePcmOccurrence>? = null
            for (witness in witnesses) {
                if (witness.phase != phase || witness.value.currentWindowIndex != 0 || witness.value.readingWindowIndex != 1 ||
                    witness.value.playWhenReady != false || witness.value.isPlaying != false) continue
                val first = sources.singleOrNull { witness.value.matches(it) } ?: continue
                val second = sources.singleOrNull { witness.value.matchesReading(it) } ?: continue
                if (first.occurrenceToken != second.occurrenceToken && first.queueOccurrenceToken != second.queueOccurrenceToken) {
                    match = first to second; break
                }
            }
            match
        }
        if (pair != null) readAheadPair.compareAndSet(null, pair)
        return pair != null
    }
    fun readAheadMatches(first: NativePcmOccurrence, second: NativePcmOccurrence): Boolean {
        val saved = readAheadPair.get() ?: return false
        return saved.first == base(first) && saved.second == base(second)
    }
    fun stop() { stopping.set(true) }
    fun isStopped() = !thread.isAlive
}
