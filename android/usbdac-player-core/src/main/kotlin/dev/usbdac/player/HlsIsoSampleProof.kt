package dev.usbdac.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.MediaSource
import java.math.BigInteger
import java.security.MessageDigest

/** Source-owned fMP4 proof. No receipt is issued from a URL or playlist alone. */
@OptIn(UnstableApi::class)
internal object HlsIsoSampleProof {
    data class Proven(val sample: HlsProducerScopes.Sample, val config: AdaptiveEac3Initialization.Configuration,
        val expected: AdaptiveEac3Fragment.ResolvedSample, val selected: HlsSelectedLoadCandidate,
        val initialization: HlsInitConfigurationReceipts.Receipt, val lastSampleInOpen: Boolean,
        val moofOffset: Long, val lastSampleInMoof: Boolean, val firstMoofForTrack: Boolean)
    private data class InitEvidence(val open: HlsObservedOpens.Open, val attempts: List<Pair<Long, Long>>,
        val inputs: Set<androidx.media3.extractor.ExtractorInput>)
    private fun initOpen(state: AdaptiveManifestProvenance, selected: HlsSelectedLoadCandidate): InitEvidence? {
        val map = selected.initMap ?: return null
        val spans = state.hlsScopes.snapshot().filter { it.call.sourceEpoch == selected.sourceEpoch && it.call.generation == selected.extractorGeneration }
        val openSnapshot = state.hlsOpens.snapshot()
        var combinedView: HlsByteView? = null
        var success = false
        try {
        val available = openSnapshot.filter { open -> open.sourceEpoch == selected.sourceEpoch && open.request.uri == map.uri &&
            spans.any { !it.input && it.owner == open.owner && it.session == open.session } }
        val first = available.filter { it.request.position == map.offset && it.request.length == map.length }.singleOrNull() ?: return null
        val last = available.filter { it.complete && it.effectiveUri == first.effectiveUri && HlsSelectedLoadJoin.isSubrange(first.request, it.request) }.maxByOrNull { it.startedMs } ?: return null
        val combined = HlsSelectedLoadJoin.combineAttempts(state, selected.sourceEpoch, selected.extractorGeneration, first.request, last) ?: return null
        combinedView = combined.first.bytes
        if (map.length != androidx.media3.common.C.LENGTH_UNSET.toLong() && combined.first.bytes.size.toLong() != map.length) return null
        val inputs = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<androidx.media3.extractor.ExtractorInput, Boolean>())
        for ((owner, session) in combined.second) {
            val attempt = available.singleOrNull { it.owner == owner && it.session == session } ?: return null
            val related = spans.filter { !it.input && it.owner == owner && it.session == session }
            val currentInputs = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<androidx.media3.extractor.ExtractorInput, Boolean>())
            related.forEach { currentInputs.add(it.call.original) }
            if (currentInputs.size != 1) return null
            val input = currentInputs.single(); inputs.add(input)
            val observed = spans.filter { it.input && it.call.original === input }
            if (observed.isEmpty() || observed.any { span ->
                    val start = try { Math.subtractExact(span.position, attempt.retainedPosition) } catch (_: ArithmeticException) { return@any true }
                    start < 0 || start > attempt.bytes.size || span.bytes.size.toLong() > attempt.bytes.size - start ||
                        attempt.bytes.read(start, span.bytes.size)?.contentEquals(span.bytes) != true
                }) return null
        }
        val result = InitEvidence(combined.first, combined.second, inputs)
        success = true
        return result
        } finally {
            openSnapshot.forEach { it.bytes.close() }
            if (!success) combinedView?.close()
        }
    }
    private fun initReceipt(state: AdaptiveManifestProvenance, selected: HlsSelectedLoadCandidate): HlsInitConfigurationReceipts.Receipt? {
        val map = selected.initMap ?: return null
        val key = HlsInitConfigurationReceipts.Key(selected.sourceEpoch, selected.extractorGeneration, map)
        val spans = state.hlsScopes.snapshot().filter { it.call.sourceEpoch == selected.sourceEpoch && it.call.generation == selected.extractorGeneration }
        val openSnapshot = state.hlsOpens.snapshot()
        val hasInFlight = try {
            openSnapshot.any { open -> open.sourceEpoch == selected.sourceEpoch && open.request.uri == map.uri &&
                open.request.position >= map.offset &&
                (map.length == C.LENGTH_UNSET.toLong() || open.request.position - map.offset < map.length) &&
                spans.any { !it.input && it.owner == open.owner && it.session == open.session } && !open.closed }
        } finally { openSnapshot.forEach { it.bytes.close() } }
        if (hasInFlight) return null
        val actual = initOpen(state, selected)
        if (actual != null) try {
            val open = actual.open
            if (open.bytes.size !in 1..(2L * 1024 * 1024)) return null
            val originalInit = open.bytes.read(0, open.bytes.size.toInt()) ?: return null
            val configurations = AdaptiveEac3Initialization.inspect(originalInit) ?: return null
            val effective = open.effectiveUri ?: return null
            val validator = open.responseHeaders.entries.firstOrNull { it.key.equals("ETag", ignoreCase = true) }
                ?.value?.singleOrNull()?.takeIf { it.length >= 2 && it.first() == '"' && it.last() == '"' && !it.startsWith("W/", ignoreCase = true) }
            val receipt = HlsInitConfigurationReceipts.Receipt(key, effective, digest(originalInit), validator, configurations)
            if (!state.hlsInitializations.offer(receipt)) return null
            state.hlsScopes.detachCreationInput(selected.extractorGeneration)
            actual.attempts.forEach { (owner, session) -> state.hlsOpens.discard(owner, session) }
            actual.inputs.forEach(state.hlsScopes::discardInputIfIdle)
        } finally { actual.open.bytes.close() }
        return state.hlsInitializations.find(key)
    }
    fun prove(state: AdaptiveManifestProvenance, period: MediaSource.MediaPeriodId, sample: HlsProducerScopes.Sample): Proven? {
        val selected = HlsSelectedLoadJoin.candidate(state, period, sample) ?: return null
        try {
        val init = initReceipt(state, selected) ?: return null
        val configurations = init.configurations
        // TrackOutput IDs are extractor output indices, not necessarily MP4 track IDs.
        // Bind by the observed format and a unique exact track/sample/time match instead.
        // This tee is installed around the library's pinned stock HLS extractor.
        // Its raw pre-SampleQueue E-AC-3 Format.id is the decimal MP4 track ID.
        val rawId = sample.format.id ?: return null
        val trackId = rawId.toLongOrNull()?.takeIf { it > 0 && it.toString() == rawId } ?: return null
        val possible = configurations.filter { it.trackId == trackId && it.extension != AdaptiveEac3Initialization.Extension.UNKNOWN &&
            (sample.format.sampleRate <= 0 || sample.format.sampleRate == it.sampleRate) }
        if (possible.isEmpty()) return null
        val top = state.hlsBoxes.scan(HlsResourceBoxReceipts.Key(selected.sourceEpoch, selected.loadTaskId),
            selected.originalDataSpec.position, selected.originalDataSpec.length, selected.open.bytes) ?: return null
        if (top.any { it.type in setOf("senc", "saiz", "saio", "pssh") }) return null
        data class Match(val config: AdaptiveEac3Initialization.Configuration, val sample: AdaptiveEac3Fragment.ResolvedSample,
            val moofOffset: Long, val last: Boolean)
        val matches = ArrayList<Match>()
        val lastEnds = HashMap<Long, Long>()
        val firstMoofs = HashMap<Long, Long>()
        for (box in top.filter { it.type == "moof" }) {
            val absolute = box.start
            for (config in possible) {
                val key = HlsFragmentReceipts.Key(selected.sourceEpoch, selected.loadTaskId, absolute, config.trackId,
                    config.entryIndex, config.initializationDigest().joinToString("") { "%02x".format(it.toInt() and 255) })
                val relative = try { Math.subtractExact(box.start, selected.originalDataSpec.position) } catch (_: ArithmeticException) { return null }
                val moofSize = box.end - box.start
                if (relative < 0 || moofSize !in 1..(2L * 1024 * 1024)) return null
                val cached = state.hlsFragments.find(key, selected.attempts, selected.open.bytes, relative)
                val resolved = (cached ?: run {
                    val moof = selected.open.bytes.read(relative, moofSize.toInt()) ?: return null
                    state.hlsFragments.resolve(key, moof, config, selected.attempts)
                })?.samples ?: continue
                firstMoofs[config.trackId] = minOf(firstMoofs[config.trackId] ?: absolute, absolute)
                for (item in resolved) {
                    val end = try { Math.addExact(item.absoluteOffset, item.size.toLong()) } catch (_: ArithmeticException) { return null }
                    lastEnds[config.trackId] = maxOf(lastEnds[config.trackId] ?: 0, end)
                    val start = try { Math.subtractExact(item.absoluteOffset, selected.open.request.position) } catch (_: ArithmeticException) { return null }
                    if (start < 0 || (selected.open.request.length != C.LENGTH_UNSET.toLong() &&
                            (start > selected.open.request.length || item.size.toLong() > selected.open.request.length - start))) return null
                    if (top.none { it.type == "mdat" && item.absoluteOffset >= it.payload && end <= it.end }) {
                        if (!selected.open.closed && start >= selected.open.bytes.size) continue
                        return null
                    }
                    // Other resolved samples may lie later in the same still-loading mdat.
                    if (start > selected.open.bytes.size || item.size.toLong() > selected.open.bytes.size - start) {
                        if (selected.open.closed) return null
                        continue
                    }
                    if (item.size != sample.bytes.size || selected.open.bytes.read(start, item.size)?.contentEquals(sample.bytes) != true) continue
                    val rawUs = try { BigInteger.valueOf(item.decodeTime).multiply(BigInteger.valueOf(1_000_000)).divide(BigInteger.valueOf(config.timeScale)).longValueExact() }
                        catch (_: ArithmeticException) { return null }
                    val adjusted = try { Math.addExact(rawUs, sample.adjusterOffsetUs) } catch (_: ArithmeticException) { return null }
                    val nonSync = item.flags and 0x10000L != 0L
                    if (adjusted != sample.timeUs || nonSync == (sample.flags and C.BUFFER_FLAG_KEY_FRAME != 0)) continue
                    matches.add(Match(config, item, absolute, item.ordinal == resolved.last().ordinal))
                }
            }
        }
        return matches.singleOrNull()?.let {
            val end = try { Math.addExact(it.sample.absoluteOffset, it.sample.size.toLong()) } catch (_: ArithmeticException) { return null }
            Proven(sample, it.config, it.sample, selected, init, selected.open.closed && lastEnds[it.config.trackId] == end,
                it.moofOffset, it.last, firstMoofs[it.config.trackId] == it.moofOffset)
        }
        } finally { selected.open.bytes.close() }
    }
    fun digest(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)
}
