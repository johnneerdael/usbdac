package dev.usbdac.player

import android.os.SystemClock
import dev.usbdac.StreamEncoding
import dev.usbdac.media3.NativePcmNumericKind
import dev.usbdac.media3.PcmFrameDomain
import dev.usbdac.media3.PcmFrameRange
import dev.usbdac.media3.PcmLayoutDescriptor
import dev.usbdac.media3.PcmLayoutEvidence
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/** Playback-worker report owner. Only one co-observed slot checkpoint enters each snapshot. */
internal class ConfiguredSignalOwner(private val intent: ConfiguredSignalIntent) {
    private val mutable = MutableStateFlow<ConfiguredSignalSnapshot?>(null)
    val snapshots: StateFlow<ConfiguredSignalSnapshot?> = mutable.asStateFlow()
    private val eventLock = Any()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val boundaries = java.util.ArrayDeque<ConfiguredSignalSnapshot>()
    private var ordinary: ConfiguredSignalSnapshot? = null
    private var listening = false
    val events: Flow<ConfiguredSignalSnapshot> = flow {
        synchronized(eventLock) { listening = true; if (boundaries.isEmpty() && ordinary == null) ordinary = mutable.value }
        wake.trySend(Unit)
        try { for (ignored in wake) { while (true) { val next = pollEvent() ?: break; emit(next) } } }
        finally { synchronized(eventLock) { listening = false; boundaries.clear(); ordinary = null } }
    }
    private fun pollEvent(): ConfiguredSignalSnapshot? = synchronized(eventLock) {
        if (boundaries.isNotEmpty()) boundaries.removeFirst() else ordinary.also { ordinary = null }
    }
    fun drainEvents(): List<ConfiguredSignalSnapshot> = buildList { while (true) add(pollEvent() ?: break) }
    private val overflowState = MutableStateFlow(false)
    val overflow: StateFlow<Boolean> = overflowState.asStateFlow()
    private var pending: ConfiguredSignalSnapshot? = null
    @Volatile private var pendingHandler: android.os.Handler? = null
    private val flushPending = Runnable {
        pending?.let { pending = null; deliver(it, false) }
    }
    private var revision = 0L
    private var lastPublishMs = 0L
    private var current: ConfiguredSignalSnapshot? = null
    private data class EpochKey(val visit: Long, val selection: Long, val domain: ConfiguredFrameDomain, val source: Long)
    private val epochIds = LinkedHashMap<EpochKey, Long>()
    private data class ConfigKey(val visit: Long, val selection: Long, val source: Long, val output: Long?)
    private val configIds = LinkedHashMap<ConfigKey, Long>()
    private var nextConfiguration = 0L
    private var nextEpoch = 0L
    private fun diagnosticConfiguration(visit: Long, selection: Long, source: Long?, output: Long?): Long? {
        if (source == null || source <= 0) return null
        val key = ConfigKey(visit, selection, source, output)
        return configIds.getOrPut(key) {
            if (configIds.size >= 64) configIds.remove(configIds.keys.first())
            Math.addExact(nextConfiguration, 1).also { nextConfiguration = it }
        }
    }
    private fun diagnosticEpoch(visit: Long, selection: Long, domain: ConfiguredFrameDomain, source: Long): Long {
        val key = EpochKey(visit, selection, domain, source)
        return epochIds.getOrPut(key) {
            if (epochIds.size >= 64) epochIds.remove(epochIds.keys.first())
            Math.addExact(nextEpoch, 1).also { nextEpoch = it }
        }
    }
    private fun next() = Math.addExact(revision, 1).also { revision = it }
    private fun safePublicText(value: String?, limit: Int): String? = value?.takeIf { text ->
        text.isNotEmpty() && text.toByteArray(Charsets.UTF_8).size <= limit &&
            text.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in "._+:-" }
    }
    private fun roleLayout(layout: PcmLayoutDescriptor?): List<String>? = layout?.orderedChannels?.map { it.position.name }
        ?.takeIf { names -> names.size <= 32 && names.distinct().size == names.size && names.all { it in ConfiguredSignalJson.roles } }
    private fun evidence(layout: PcmLayoutDescriptor?): ConfiguredLayoutEvidence? = when (layout?.evidence) {
        PcmLayoutEvidence.WAVE_HEADER, PcmLayoutEvidence.CAF_HEADER -> ConfiguredLayoutEvidence.SOURCE_HEADER
        PcmLayoutEvidence.DECODER_CHANNEL_LAYOUT, PcmLayoutEvidence.EAC3_PRESENTATION -> ConfiguredLayoutEvidence.DECODER_LAYOUT
        PcmLayoutEvidence.TRUSTED_CALLER -> ConfiguredLayoutEvidence.TRUSTED_CALLER
        null -> null
        else -> ConfiguredLayoutEvidence.UNKNOWN
    }
    private fun range(value: PcmFrameRange?, visit: Long, selection: Long): ConfiguredSignalRange? = value?.let {
        val domain = when (it.domain) { PcmFrameDomain.SOURCE -> ConfiguredFrameDomain.SOURCE; PcmFrameDomain.PLAYABLE -> ConfiguredFrameDomain.PLAYABLE
            PcmFrameDomain.TRANSFORM -> ConfiguredFrameDomain.TRANSFORM; PcmFrameDomain.WIRE -> ConfiguredFrameDomain.WIRE; PcmFrameDomain.ANDROID -> ConfiguredFrameDomain.ANDROID }
        ConfiguredSignalRange(domain, diagnosticEpoch(visit, selection, domain, it.epoch), it.start, it.endExclusive)
    }
    fun capture(visit: Long, selectionRevision: Long, facts: ConfiguredSignalPhysicalFacts?, terminal: Boolean = false) {
        if (visit <= 0 || selectionRevision <= 0) return
        if (pendingHandler == null) android.os.Looper.myLooper()?.let { pendingHandler = android.os.Handler(it) }
        val old = current
        if (terminal && facts == null && old?.active == true && old.binding?.visit == visit && old.binding?.selectionRevision == selectionRevision) {
            if (!old.terminal) publish(old.copy(revision = next(), terminal = true,
                routing = old.routing?.copy(phase = ConfiguredSignalPhase.RETIRING),
                limitations = old.limitations?.let { it.copy(codes = (it.codes + "retirement_unresolved").distinct().sorted()) }), immediate = true)
            return
        }
        if (old != null && old.active && (old.binding?.visit != visit || old.binding?.selectionRevision != selectionRevision)) {
            if (!old.terminal) return // A new selection is not evidence that the old output reached its boundary.
            publish(ConfiguredSignalSnapshot(next(), false, false), immediate = true)
            epochIds.clear(); configIds.clear()
        }
        val numeric = facts?.decodedNumeric
        val originalBits = facts?.originalSourcePrecisionBits?.takeIf { it in 1..64 }
        val decodedEvidence = evidence(numeric?.layout)
        val decodedLayout = if (decodedEvidence != null && decodedEvidence != ConfiguredLayoutEvidence.UNKNOWN) roleLayout(numeric?.layout) else null
        val decoded = if (numeric != null) {
            ConfiguredSignalDecoded(if (numeric.kind == NativePcmNumericKind.IEEE_FLOAT32) ConfiguredPcmKind.IEEE_FLOAT else ConfiguredPcmKind.SIGNED_INTEGER,
                numeric.storageBytes * 8, numeric.validBits, originalBits, numeric.sampleRate, numeric.channels, decodedLayout, decodedEvidence)
        } else facts?.decodedFormat?.let { format ->
            val width = when (format.pcmEncoding) { androidx.media3.common.C.ENCODING_PCM_16BIT -> 16; androidx.media3.common.C.ENCODING_PCM_24BIT -> 24
                androidx.media3.common.C.ENCODING_PCM_32BIT, androidx.media3.common.C.ENCODING_PCM_FLOAT -> 32; else -> return@let null }
            if (format.sampleRate !in 1..768000 || format.channelCount !in 1..32) return@let null
            ConfiguredSignalDecoded(if (format.pcmEncoding == androidx.media3.common.C.ENCODING_PCM_FLOAT) ConfiguredPcmKind.IEEE_FLOAT else ConfiguredPcmKind.SIGNED_INTEGER,
                width, null, originalBits, format.sampleRate, format.channelCount, null, null)
        }
        val physical = facts?.physicalFormat ?: facts?.outputFormat?.takeIf { facts.actualOutput == ConfiguredActualOutput.DIRECT_USB }
        val pcmTarget = physical?.let {
            val encoding = when (it.encoding) { StreamEncoding.PCM -> ConfiguredTargetEncoding.PCM_SIGNED
                StreamEncoding.PCM_U8 -> ConfiguredTargetEncoding.PCM_UNSIGNED8; StreamEncoding.PCM_FLOAT32 -> ConfiguredTargetEncoding.PCM_FLOAT32
                StreamEncoding.DOP -> ConfiguredTargetEncoding.DOP; StreamEncoding.DSD_NATIVE -> ConfiguredTargetEncoding.NATIVE_DSD }
            ConfiguredSignalTarget(encoding, it.sampleRate.takeIf { rate -> rate > 0 }, it.counterRateHz.takeIf { rate -> rate > 0 },
                it.channels, it.subslotBytes, if (encoding == ConfiguredTargetEncoding.PCM_FLOAT32) null else it.validBits,
                null, null, when { facts?.actualOutput == ConfiguredActualOutput.DIRECT_USB -> ConfiguredRouteEvidence.DIRECT_ATTACHMENT
                    facts?.routeObserved == true -> ConfiguredRouteEvidence.OBSERVED_AUDIO_TRACK
                    else -> ConfiguredRouteEvidence.REQUEST_ONLY })
        }
        val encodedTrack = facts?.encodedTrackConfig
        val encodedChannels = encodedTrack?.channelConfig?.let { mask ->
            dev.usbdac.media3.PcmLayouts.fromAndroidMask(mask, PcmLayoutEvidence.DECODER_CHANNEL_LAYOUT)?.orderedChannels?.size
        }
        val target = pcmTarget ?: if (encodedTrack != null && encodedChannels != null) ConfiguredSignalTarget(
            ConfiguredTargetEncoding.PLATFORM_ENCODED, encodedTrack.sampleRate.takeIf { it > 0 }, null, encodedChannels,
            null, null, null, null, ConfiguredRouteEvidence.REQUEST_ONLY) else null
        val p = facts?.progress
        val rawPhysicalEpoch = facts?.physicalOutputEpoch
        val physicalDomain = facts?.physicalDomain
        val reportPhysicalEpoch = if (rawPhysicalEpoch != null && physicalDomain != null)
            diagnosticEpoch(visit, selectionRevision, physicalDomain, rawPhysicalEpoch) else null
        val summaries = facts?.summaries.orEmpty().takeLast(2).reversed().mapNotNull { summary ->
            val related = facts?.dependencies.orEmpty().filter { dependency ->
                (summary.nativeOccurrence != null && dependency.occurrence == summary.nativeOccurrence) ||
                    (summary.dsdOccurrence != null && dependency.dsdSpan?.occurrence == summary.dsdOccurrence) ||
                    (summary.stockOccurrenceToken != null && dependency.stockOccurrenceToken == summary.stockOccurrenceToken)
            }
            if (related.isEmpty()) null else ConfiguredDependencySummary(null,
                range(summary.playable, visit, selectionRevision), range(summary.generated, visit, selectionRevision),
                range(summary.physicallyAccepted, visit, selectionRevision), related.any { it.converterMayShareDependencies }, false)
        }
        val acceptedFrames = facts?.directAcceptedFrames ?: p?.acceptedWireFrames
        val presentedFrames = facts?.directPresentedFrames
        val pendingFrames = facts?.directPendingFrames ?: p?.pendingWireFrames?.toLong()
        val progress = if (p != null || acceptedFrames != null || presentedFrames != null || pendingFrames != null) {
            val accepted = if (physicalDomain != null && reportPhysicalEpoch != null && acceptedFrames != null && acceptedFrames >= 0)
                ConfiguredSignalRange(physicalDomain, reportPhysicalEpoch, 0, acceptedFrames) else null
            val presented = if (physicalDomain != null && reportPhysicalEpoch != null && presentedFrames != null && presentedFrames >= 0 &&
                acceptedFrames != null && presentedFrames <= acceptedFrames && facts?.physicalPlayedIsPresentationEstimate == false)
                ConfiguredSignalRange(physicalDomain, reportPhysicalEpoch, 0, presentedFrames) else null
            ConfiguredSignalProgress(null, null, null, accepted, presented, pendingFrames?.takeIf { it >= 0 },
                when { accepted == null || p?.transformPoisoned == true -> ConfiguredProgressCertainty.ACCEPTANCE_UNKNOWN
                    presented != null -> ConfiguredProgressCertainty.EXACT_ACCEPTANCE
                    facts?.physicalPlayedIsPresentationEstimate == true -> ConfiguredProgressCertainty.PRESENTATION_ESTIMATE
                    else -> ConfiguredProgressCertainty.PRESENTATION_UNKNOWN }, summaries)
        } else null
        val sourcePrecisionLost = originalBits != null && (
            (decoded != null && when (decoded.kind) {
                ConfiguredPcmKind.IEEE_FLOAT -> originalBits > 24
                ConfiguredPcmKind.SIGNED_INTEGER -> originalBits > (decoded.validBits ?: decoded.containerBits)
            }) || (physical != null && when (physical.encoding) {
                StreamEncoding.PCM -> originalBits > physical.validBits
                StreamEncoding.PCM_FLOAT32 -> originalBits > 24
                StreamEncoding.PCM_U8 -> originalBits > 8
                else -> false
            }))
        val processing = if (sourcePrecisionLost) ConfiguredProcessing.LOSSY_CONVERSION else facts?.processing
        val mime = facts?.inputMime?.takeIf { it.length <= 96 && it.startsWith("audio/") && it.all { ch -> ch in 'a'..'z' || ch in '0'..'9' || ch in "/._+-" } }
        val decoder = safePublicText(facts?.decoder, 128)
        val engine = safePublicText(facts?.engineVersion, 96)
        val settings = safePublicText(facts?.settings, 128)
        val codec = if (processing != null || facts?.payload != null || mime != null || decoder != null || engine != null || settings != null)
            ConfiguredSignalCodec(mime, decoder, engine, settings, processing, facts?.payload, facts?.jocMetadataPresent) else null
        val codes = linkedSetOf<String>()
        if (terminal) codes += "retirement_unresolved"
        if (sourcePrecisionLost) codes += "source_precision_not_preserved"
        if (decoded != null && originalBits == null) codes += "source_precision_unknown"
        if (decoded != null && decoded.layout == null) codes += "layout_unknown"
        if (target == null) codes += "output_tuple_unavailable"
        if (facts?.actualOutput != ConfiguredActualOutput.DIRECT_USB && facts?.routeObserved != true) codes += "route_not_observed"
        if (progress != null && progress.accepted == null) codes += "physical_acceptance_unknown"
        if (facts?.acceptedPresentationUnknown == true) codes += "accepted_tail_presentation_unknown"
        if (facts?.physicalPlayedIsPresentationEstimate == true) codes += "presentation_counter_estimate"
        if (facts?.payload == ConfiguredPayload.PLATFORM_ENCODED_ORIGINAL || facts?.payload == ConfiguredPayload.CUSTOM_IEC) codes += "receiver_rendering_unknown"
        if (facts == null) codes += "report_fact_unavailable"
        if (facts != null && (facts.decoder != null && decoder == null || facts.engineVersion != null && engine == null || facts.settings != null && settings == null)) codes += "report_detail_omitted"
        if (facts != null && facts.summaries.size > summaries.size) codes += "summary_omitted"
        val routing = ConfiguredSignalRouting(intent.requestedPcm, intent.requestedDrm, intent.requestedSecurity,
            null, intent.effectiveDrmTarget, intent.effectiveSecurity, null, facts?.actualOutput,
            if (terminal) ConfiguredSignalPhase.RETIRING else if (target == null) ConfiguredSignalPhase.PENDING
            else if (facts?.actualOutput == null) ConfiguredSignalPhase.WAITING else ConfiguredSignalPhase.ACTIVE)
        val value = ConfiguredSignalSnapshot(next(), true, terminal,
            ConfiguredSignalBinding(visit, selectionRevision,
                diagnosticConfiguration(visit, selectionRevision, facts?.configurationRevision, facts?.physicalOutputEpoch),
                null, reportPhysicalEpoch, null), routing, decoded, target, progress, null, codec,
            ConfiguredSignalLimitations(codes.sorted(), ((facts?.summaries?.size ?: 0) - summaries.size).coerceAtLeast(0).toLong(), facts?.acceptedPresentationUnknown, null))
        if (!terminal && old != null && old.copy(revision = value.revision) == value) return
        val boundary = terminal || old?.binding?.visit != visit || old?.binding?.selectionRevision != selectionRevision ||
            old?.routing != value.routing || old?.target != value.target || old?.decoded != value.decoded || old?.codec != value.codec ||
            old?.binding?.configurationRevision != value.binding?.configurationRevision
        publish(value, immediate = boundary)
    }
    fun noteTerminalRetirement(visit: Long, selectionRevision: Long, outcome: PlaybackRetirementOutcome) {
        val handler = pendingHandler ?: return
        handler.post {
            val old = current ?: return@post
            if (!old.active || !old.terminal || old.binding?.visit != visit || old.binding?.selectionRevision != selectionRevision) return@post
            val limits = checkNotNull(old.limitations)
            val codes = when (outcome) {
                PlaybackRetirementOutcome.SUCCEEDED -> limits.codes - "retirement_unresolved"
                else -> (limits.codes + "retirement_unresolved").distinct().sorted()
            }
            val phase = when (outcome) {
                PlaybackRetirementOutcome.SUCCEEDED -> ConfiguredSignalPhase.RETIRING
                PlaybackRetirementOutcome.FAILED -> ConfiguredSignalPhase.FAILED
                PlaybackRetirementOutcome.UNRESOLVED -> ConfiguredSignalPhase.UNRESOLVED
            }
            val updated = old.copy(revision = next(), routing = old.routing?.copy(phase = phase), limitations = limits.copy(codes = codes))
            if (old.copy(revision = updated.revision) != updated) publish(updated, immediate = true)
        }
    }
    private fun deliver(value: ConfiguredSignalSnapshot, boundary: Boolean) {
        current = value; lastPublishMs = SystemClock.elapsedRealtime(); mutable.value = value
        synchronized(eventLock) {
            if (listening) {
                if (boundary) {
                    ordinary = null
                    if (boundaries.size >= 4) overflowState.value = true else boundaries.addLast(value)
                } else ordinary = value
                wake.trySend(Unit)
            }
        }
    }
    private fun publish(value: ConfiguredSignalSnapshot, immediate: Boolean) {
        val bounded = try { ConfiguredSignalJson.bounded(value).first } catch (failure: RuntimeException) {
            android.util.Log.w("UsbDacPlayer", "Configured signal checkpoint unavailable", failure)
            if (!value.terminal || !value.active) return
            val reduced = value.copy(decoded = null, target = null, progress = null, volume = null, codec = null,
                limitations = ConfiguredSignalLimitations(listOf("report_detail_omitted", "report_fact_unavailable"), 0, null, null))
            try { ConfiguredSignalJson.bounded(reduced).first } catch (_: RuntimeException) { return }
        }
        val now = SystemClock.elapsedRealtime()
        if (!immediate && now - lastPublishMs < 250) {
            current = bounded; pending = bounded
            val handler = pendingHandler ?: android.os.Looper.myLooper()?.let { android.os.Handler(it) }?.also { pendingHandler = it }
            handler?.removeCallbacks(flushPending)
            handler?.postDelayed(flushPending, (250 - (now - lastPublishMs)).coerceAtLeast(1))
            return
        }
        pending = null; pendingHandler?.removeCallbacks(flushPending)
        deliver(bounded, immediate)
    }

}

/** Frozen requested policy, distinct from actual routing evidence. */
data class ConfiguredSignalIntent(val requestedPcm: ConfiguredRequestedPcm, val requestedDrm: ConfiguredRequestedDrm,
    val requestedSecurity: ConfiguredSecurity, val effectiveDrmTarget: ConfiguredDrmTarget, val effectiveSecurity: ConfiguredSecurity)
