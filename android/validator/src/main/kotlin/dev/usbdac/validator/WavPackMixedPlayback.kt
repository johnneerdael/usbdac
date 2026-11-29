package dev.usbdac.validator

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import dev.usbdac.StreamEncoding
import dev.usbdac.formats.archive.ArchiveFormats
import dev.usbdac.formats.openmpt.OpenMptFormats
import dev.usbdac.media3.NativePcmObservationChannel
import dev.usbdac.player.OutputFactoryAudit
import dev.usbdac.player.UsbDacPlayback
import dev.usbdac.player.UsbDacPlayer
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** One normal Player across essential, two independently associated WV pairs, float, and stock. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class WavPackMixedPlayback(private val app: Context, private val corpus: ReferenceCorpus.Corpus,
    private val trackerMix: Boolean = false, private val complete: (JSONObject) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private val target = MixedOutputSource()
    private val cases = corpus.cases.associateBy { it.id }
    private val refs = if (trackerMix) mapOf(0 to cases.getValue("wv-i16-pure"), 1 to cases.getValue("openmpt-xm"), 3 to cases.getValue("flac16"),
        4 to cases.getValue("openmpt-it"), 5 to cases.getValue("openmpt-mod")) else mapOf(0 to cases.getValue("flac16"), 1 to cases.getValue("wv-i16-pure"),
        2 to cases.getValue("wv-i16-corrected"), 3 to cases.getValue("wv-i16-alternate-corrected"),
        4 to cases.getValue("wv-f32-pure"), 5 to cases.getValue("alac24-mov"), 7 to cases.getValue("wv-i24-pure"))
    private val channel = NativePcmObservationChannel(UUID.randomUUID().toString())
    private val stockIndex = if (trackerMix) 2 else 6
    private val lastIndex = if (trackerMix) 5 else 7
    private val seekIndex = if (trackerMix) 4 else 3
    private val observer = NativeValidationObserver(refs.getValue(0), channel, refs, stockWindowIndex = stockIndex)
    private var playback: UsbDacPlayback? = null
    private var audit: OutputFactoryAudit? = null
    private var resolver: WavPackResolver? = null
    private var terminal = false; private var releasing = false; private var releaseError = false
    private var seekStarted = false; private var stockStartedAt: Long? = null; private var stockAccepted = 0L; private var stockPosition = 0L
    private var stockPauseScheduled = false; private var stockPauseValid = false; private var stockClockWitness = false
    private var pausedReadAhead = false
    private var initialEpochs: Map<Int, NativeValidationObserver.EpochSummary> = emptyMap()
    private var repeatPhase = false; private var repeatTransitions = 0
    private var repeatOccurrences: List<String> = emptyList()
    private val firstTransitions = mutableListOf<Int>()
    private val timeout = Runnable { finish("deadline_exceeded") }
    private val poll = object : Runnable {
        override fun run() {
            val player = playback?.player ?: return
            if (!terminal && !seekStarted && player.currentMediaItemIndex == stockIndex) {
                stockPosition = maxOf(stockPosition, player.currentPosition)
                val snapshot = target.snapshot(); val played = target.playedFramesSnapshot()
                if (snapshot.activeBitDepth == 16 && snapshot.stockPcm16Frames > 0 && (played ?: 0) > 0 && player.currentPosition > 0) stockClockWitness = true
                if (!stockPauseScheduled && stockClockWitness && player.currentPosition >= 150) {
                    stockPauseScheduled = true; player.pause(); val beforePosition = player.currentPosition; val beforePlayed = target.playedFramesSnapshot()
                    main.postDelayed({
                        if (!terminal && !seekStarted && player.currentMediaItemIndex == stockIndex) {
                            val after = target.playedFramesSnapshot(); val delta = if (beforePlayed != null && after != null) after - beforePlayed else Long.MAX_VALUE
                            stockPauseValid = player.currentPosition - beforePosition in 0L..20L && delta in 0L..960L
                            player.play()
                        }
                    }, 150)
                }
            }
            if (!terminal) main.postDelayed(this, 25)
        }
    }
    fun start() {
        check(Looper.myLooper() == Looper.getMainLooper())
        try {
            val keyA = UUID.randomUUID().toString(); val keyB = UUID.randomUUID().toString()
            val selectedResolver = if (trackerMix) null else WavPackResolver.mapped(mapOf(keyA to refs.getValue(2), keyB to refs.getValue(3)))
            resolver = selectedResolver
            val component = if (trackerMix) OpenMptFormats(channel, selectedResolver) else ArchiveFormats(channel, selectedResolver)
            val coverage = if (trackerMix) "essential-wavpack-openmpt-render-only:no-native-dsd-dop-iec-output" else "essential-wavpack-decoder-only:no-native-dsd-dop-iec-output"
            val guard = OutputFactoryAudit.silentSuppliedPcm(channel.observerToken, target, component, coverage); audit = guard
            val handle = UsbDacPlayer.Builder(app).setPcmOutputSource(target).setPlaybackExtension(component).setOutputFactoryAudit(guard).build()
            playback = handle
            handle.addNativePresentationWitness { observer.witness("mixed", it) }
            handle.player.setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), false)
            val items = (0..lastIndex).map { index ->
                val file = if (index == stockIndex) corpus.stockProbe else refs.getValue(index).file
                val repeated = if (trackerMix) index in setOf(1,4,5) else index in 2..3
                val builder = MediaItem.Builder().setUri(Uri.fromFile(file)).setMediaId(if (repeated) { if (trackerMix) "mixed-tracker-repeated" else "mixed-wv-corrected-repeated" } else "mixed-$index")
                if (!trackerMix) when (index) { 2 -> builder.setCustomCacheKey(keyA); 3 -> builder.setCustomCacheKey(keyB) }
                builder.build()
            }
            handle.player.addListener(object : Player.Listener {
                override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                    if (repeatPhase && reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT) {
                        repeatTransitions++
                        if (repeatTransitions >= 2) {
                            handle.player.repeatMode = Player.REPEAT_MODE_OFF
                            handle.player.pause()
                            awaitRepeatEvidence(SystemClock.elapsedRealtime() + 5000)
                        }
                    }
                    val index = handle.player.currentMediaItemIndex
                    if (!seekStarted && mediaItem != null) {
                        firstTransitions += index
                        val accepted = target.snapshot().acceptedFrames
                        if (index == stockIndex) stockStartedAt = accepted
                        if (index == stockIndex + 1) stockAccepted = accepted - (stockStartedAt ?: accepted)
                    }
                }
                override fun onPlaybackStateChanged(state: Int) {
                    if (terminal || repeatPhase || state != Player.STATE_ENDED) return
                    if (!seekStarted) waitForFullEvidence(handle, SystemClock.elapsedRealtime() + 5000)
                    else waitForSeekEvidence(SystemClock.elapsedRealtime() + 5000)
                }
                override fun onPlayerError(error: PlaybackException) { if (releasing) releaseError = true else finish("player_error:${error.errorCodeName}") }
            })
            handle.player.setMediaItems(items); handle.player.prepare()
            if (trackerMix) waitForPausedReadAhead(handle, SystemClock.elapsedRealtime() + 5000) else handle.player.play()
            main.post(poll); main.postDelayed(timeout, if (trackerMix) 90000 else 40000)
        } catch (error: Throwable) { finish("setup_failed:${error.javaClass.simpleName}") }
    }
    private fun waitForPausedReadAhead(handle: UsbDacPlayback, deadline: Long) {
        if (terminal) return
        if (observer.hasReadAheadWitness("mixed")) { pausedReadAhead = true; handle.player.play(); return }
        if (SystemClock.elapsedRealtime() >= deadline) { handle.player.play(); return }
        main.postDelayed({ waitForPausedReadAhead(handle, deadline) }, 20)
    }
    private fun fullEpoch(index: Int): NativeValidationObserver.EpochSummary? = observer.unique("mixed", index) {
        it.occurrence.seekGeneration == 0L && it.eos
    }?.takeIf { observer.exactEpoch(it, 0, refs.getValue(index)) }
    private fun waitForFullEvidence(handle: UsbDacPlayback, deadline: Long) {
        if (terminal || seekStarted) return
        observer.failure()?.let { finish("observer_failed"); return }
        val epochs = refs.keys.sorted().mapNotNull { index -> fullEpoch(index)?.let { index to it } }.toMap()
        if (epochs.size == refs.size) {
            val ordered = refs.keys.sorted().map { epochs.getValue(it) }
            if (ordered.map { it.occurrence.occurrenceToken }.toSet().size != ordered.size ||
                ordered.map { it.occurrence.queueOccurrenceToken }.toSet().size != ordered.size ||
                ordered.zipWithNext().any { (a, b) -> a.lastAcceptedOrder == null || b.firstAcceptedOrder == null || a.lastAcceptedOrder >= b.firstAcceptedOrder }) {
                finish("mixed_occurrence_attribution_failed"); return
            }
            initialEpochs = epochs
            seekStarted = true; handle.player.seekTo(seekIndex, refs.getValue(seekIndex).seekMs); handle.player.play(); return
        }
        if (SystemClock.elapsedRealtime() >= deadline) { finish("mixed_full_evidence_timeout"); return }
        main.postDelayed({ waitForFullEvidence(handle, deadline) }, 20)
    }
    private fun waitForSeekEvidence(deadline: Long) {
        if (terminal || repeatPhase) return
        observer.failure()?.let { finish("observer_failed"); return }
        val full = fullEpoch(seekIndex)
        val sought = observer.unique("mixed", seekIndex) { full != null && it.occurrence.queueOccurrenceToken == full.occurrence.queueOccurrenceToken &&
            it.occurrence.seekGeneration > full.occurrence.seekGeneration && it.eos }
        if (sought != null) {
            if (!observer.exactEpoch(sought, refs.getValue(seekIndex).expectedSeekFrame(), refs.getValue(seekIndex))) { finish("mixed_seek_reference_failed"); return }
            if (!trackerMix) { finish("ended"); return }
            val player = checkNotNull(playback).player
            repeatPhase = true; player.repeatMode = Player.REPEAT_MODE_ONE
            player.seekTo(0, 0); player.play(); return
        }
        if (SystemClock.elapsedRealtime() >= deadline) { finish("mixed_seek_evidence_timeout"); return }
        main.postDelayed({ waitForSeekEvidence(deadline) }, 20)
    }
    private fun awaitRepeatEvidence(deadline: Long) {
        if (terminal) return
        val first = initialEpochs[0] ?: run { finish("repeat_initial_occurrence_missing"); return }
        val repeats = observer.summary().filter {
            it.occurrence.queueOccurrenceToken == first.occurrence.queueOccurrenceToken &&
                it.occurrence.occurrenceToken != first.occurrence.occurrenceToken &&
                observer.exactEpoch(it, 0, refs.getValue(0))
        }.distinctBy { it.occurrence.occurrenceToken }
        if (repeats.size >= 2) {
            repeatOccurrences = repeats.map { it.occurrence.occurrenceToken }
            finish("ended"); return
        }
        if (SystemClock.elapsedRealtime() >= deadline) { finish("repeat_occurrence_evidence_timeout"); return }
        main.postDelayed({ awaitRepeatEvidence(deadline) }, 20)
    }
    fun cancel() { main.post { finish("cancelled") } }
    private fun finish(reason: String) {
        if (terminal) return
        terminal = true; main.removeCallbacks(timeout); main.removeCallbacks(poll)
        try { releasing = true; playback?.release() } catch (_: Throwable) { releaseError = true } finally { releasing = false; playback = null }
        fun retire(deadline: Long) {
            if (observer.sourceRetirementsComplete() || (observer.noSourceWasCreated() && target.snapshot().opens == 0)) {
                observer.stop()
                if (observer.isStopped()) {
                    val snapshot = audit?.snapshot(); val coverage = if (trackerMix) "essential-wavpack-openmpt-render-only:no-native-dsd-dop-iec-output" else "essential-wavpack-decoder-only:no-native-dsd-dop-iec-output"
                    val auditOk = snapshot != null && snapshot.compositionVerified && snapshot.forbiddenAttempts == 0 && snapshot.nativeCoverage == coverage
                    val pairA = if (trackerMix) null else fullEpoch(2); val pairB = if (trackerMix) null else fullEpoch(3)
                    val associationIds = if (trackerMix) emptySet() else setOfNotNull(refs.getValue(2).wavPackAssociation?.associationId, refs.getValue(3).wavPackAssociation?.associationId)
                    val pairsVerified = trackerMix || (associationIds.size == 2 && resolver?.resolvedAssociations()?.containsAll(associationIds) == true &&
                        pairA != null && pairB != null && pairA.occurrence.occurrenceToken != pairB.occurrence.occurrenceToken &&
                        observer.descriptor(pairA.occurrence)?.associationId == refs.getValue(2).wavPackAssociation?.associationId &&
                        observer.descriptor(pairB.occurrence)?.associationId == refs.getValue(3).wavPackAssociation?.associationId &&
                        pairA.normalizedSha256 == refs.getValue(2).referenceSha256 && pairB.normalizedSha256 == refs.getValue(3).referenceSha256 &&
                        pairA.normalizedSha256 != pairB.normalizedSha256)
                    val output = target.snapshot()
                    val native = observer.evidence()
                    val sources = native.getJSONArray("sources")
                    val queue = initialEpochs[0]?.occurrence?.queueOccurrenceToken
                    var simultaneousRepeatChildren = false
                    for (i in 0 until sources.length()) {
                        val source = sources.getJSONObject(i)
                        if (source.optString("queue_occurrence_token") != queue) continue
                        val events = source.getJSONArray("events")
                        for (j in 0 until events.length()) {
                            val event = events.getJSONObject(j)
                            if (event.optString("state") == "child_bound" &&
                                (event.optString("detail").substringAfter("live=", "0").toIntOrNull() ?: 0) >= 2)
                                simultaneousRepeatChildren = true
                        }
                    }
                    val trackerReadAhead = !trackerMix || (pausedReadAhead && initialEpochs[0]?.let { first -> initialEpochs[1]?.let { next -> observer.readAheadMatches(first.occurrence, next.occurrence) } } == true)
                    val passed = reason == "ended" && pairsVerified && trackerReadAhead && (!trackerMix || simultaneousRepeatChildren) && !releaseError && output.retired && output.maxActive == 1 &&
                        !output.attenuationRequested && StreamEncoding.PCM in output.encodings && StreamEncoding.PCM_FLOAT32 in output.encodings &&
                        firstTransitions == (0..lastIndex).toList() && output.stockPcm16Frames > 0 && output.stockPcm16Peak > 0 && stockPosition > 0 && stockClockWitness && stockPauseValid && auditOk && observer.failure() == null
                    val evidence = native.put("factory_audit", snapshot?.let { JSONObject().put("verified", it.compositionVerified)
                        .put("forbidden_attempts", it.forbiddenAttempts).put("coverage", it.nativeCoverage) } ?: JSONObject.NULL)
                    channel.close()
                    complete(JSONObject().put("status", if (passed) "passed_software" else "failed").put("reason", reason)
                        .put("queue_occurrences", JSONArray(firstTransitions)).put("repeated_media_id_requested", true)
                        .put("player_repeat_one_transitions", if (trackerMix) repeatTransitions else JSONObject.NULL)
                        .put("player_repeat_one_exact_occurrences", if (trackerMix) JSONArray(repeatOccurrences) else JSONObject.NULL)
                        .put("simultaneous_same_source_children", if (trackerMix) simultaneousRepeatChildren else JSONObject.NULL)
                        .put("paused_known_predecessor_read_ahead", if (trackerMix) trackerReadAhead else JSONObject.NULL)
                        .put("corrected_same_media_id_requested", !trackerMix).put("corrected_same_media_id_distinct_associations_verified", if (trackerMix) JSONObject.NULL else pairsVerified)
                        .put("stock_progress_ms", stockPosition).put("stock_played_clock_witness", stockClockWitness).put("stock_pause_valid", stockPauseValid).put("stock_transition_window_frames_diagnostic", stockAccepted)
                        .put("stock_pcm16_accepted_frames", output.stockPcm16Frames).put("stock_pcm16_peak", output.stockPcm16Peak)
                        .put("max_output_leases", output.maxActive).put("opens", output.opens).put("closes", output.closes)
                        .put("encodings", JSONArray(output.encodings.map { it.name })).put("native_evidence", evidence)); return
                }
            }
            if (SystemClock.elapsedRealtime() >= deadline) {
                observer.stop(); val output = target.snapshot()
                complete(JSONObject().put("status", "unresolved").put("reason", "mixed_retirement_timeout").put("primary_outcome", reason)
                    .put("active_output_leases", output.active).put("opens", output.opens).put("closes", output.closes)
                    .put("native_evidence", observer.evidence())); return
            }
            main.postDelayed({ retire(deadline) }, 20)
        }
        retire(SystemClock.elapsedRealtime() + 5000)
    }
}
