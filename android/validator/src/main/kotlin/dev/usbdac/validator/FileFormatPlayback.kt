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
import dev.usbdac.DacException
import dev.usbdac.formats.essential.EssentialFormats
import dev.usbdac.formats.archive.ArchiveFormats
import dev.usbdac.formats.openmpt.OpenMptFormats
import dev.usbdac.media3.NativePcmObservationChannel
import dev.usbdac.media3.OutputSource
import dev.usbdac.player.OutputFactoryAudit
import dev.usbdac.player.UsbDacPlayback
import dev.usbdac.player.UsbDacPlayer
import org.json.JSONObject
import java.util.UUID

/** One bounded Player operation. The owner commits phase_started before calling start. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class FileFormatPlayback(
    private val context: Context, private val reference: ReferenceCorpus.Case, private val source: OutputSource,
    private val comparison: ValidatingOutputSource, private val silent: Boolean, private val complete: (Result) -> Unit,
) {
    data class Result(val reason: String, val fullReferenceMatches: Boolean, val seekMatches: Boolean,
        val firstEndPositionMs: Long?, val secondEndPositionMs: Long?, val positionsValid: Boolean,
        val retirementObserved: Boolean, val drained: Boolean?, val attenuationRequested: Boolean,
        val pauseValid: Boolean, val playlistValid: Boolean, val metadataValid: Boolean,
        val dacErrorCode: String?, val dacErrorDetail: String?, val nativeKeyedValid: Boolean = false,
        val nativeEvidence: JSONObject? = null, val pauseApplicable: Boolean = true,
        val retirementDetail: String? = null, val releaseFailure: String? = null)
    private enum class NativeStage { FULL, SEEK, PLAYLIST, PLAYLIST_SEEK, END_SEEK }
    private val main = Handler(Looper.getMainLooper())
    private var playback: UsbDacPlayback? = null
    private var nativeObserver: NativeValidationObserver? = null
    private var outputAudit: OutputFactoryAudit? = null
    private var terminal = false
    private var releasing = false
    private var releaseFailure: PlaybackException? = null
    private var seekStarted = false
    private var playlistStarted = false
    private var pauseScheduled = false
    private var pauseValid = false
    private var metadataValid = false
    private val playlistTransitions = mutableListOf<Pair<Int, String>>()
    private var firstEnd: Long? = null
    private var secondEnd: Long? = null
    private var dacErrorCode: String? = null
    private var dacErrorDetail: String? = null
    private var nativeStage = NativeStage.FULL
    private var nativeFull: NativeValidationObserver.EpochSummary? = null
    private var nativeSeek: NativeValidationObserver.EpochSummary? = null
    private var playlistFirst: NativeValidationObserver.EpochSummary? = null
    private var playlistSecond: NativeValidationObserver.EpochSummary? = null
    private var playlistSeek: NativeValidationObserver.EpochSummary? = null
    private var readAheadObserved = false
    private var nativeKeyedValid = false
    private var endSeekOpenAttempts = 0
    private var endSeekPositionMs: Long? = null
    private var evidencePending = false
    private val timeout = Runnable { finish("deadline_exceeded") }
    private fun coverageId() = if (reference.renderedTracker) "essential-wavpack-openmpt-render-only:no-native-dsd-dop-iec-output"
        else if (reference.codec == "WavPack") "essential-wavpack-decoder-only:no-native-dsd-dop-iec-output"
        else "essential-decoder-only:no-native-dsd-dop-iec-output"

    fun start() {
        check(Looper.myLooper() == Looper.getMainLooper())
        check(playback == null && !terminal)
        try {
            val channel = if (reference.native) NativePcmObservationChannel(UUID.randomUUID().toString()) else null
            val observer = channel?.let { NativeValidationObserver(reference, it) }
            nativeObserver = observer
            val builder = UsbDacPlayer.Builder(context).setPcmOutputSource(source)
            if (channel != null) {
                val component = if (reference.renderedTracker) OpenMptFormats(channel, repeatCount = reference.trackerRepeatCount) else if (reference.codec == "WavPack") ArchiveFormats(channel, WavPackResolver.corrected(reference)) else EssentialFormats(channel)
                builder.setPlaybackExtension(component)
                if (silent) {
                    val audit = OutputFactoryAudit.silentSuppliedPcm(channel.observerToken, source, component, coverageId())
                    outputAudit = audit; builder.setOutputFactoryAudit(audit)
                }
            }
            val handle = builder.build(); playback = handle
            if (observer != null) handle.addNativePresentationWitness { witness ->
                observer.witness(if (playlistStarted) "playlist" else "single", witness)
            }
            if (silent) {
                val attributes = AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build()
                handle.player.setAudioAttributes(attributes, false)
            }
            val uri = Uri.fromFile(reference.file)
            val item = MediaItem.Builder().setUri(uri).setMediaId("${reference.id}:single").build()
            val repeatId = "${reference.id}:repeat"
            val playlist = if (reference.native) List(2) { MediaItem.Builder().setUri(uri).setMediaId(repeatId).build() }
                else listOf(MediaItem.Builder().setUri(uri).setMediaId("${reference.id}:occurrence-0").build(),
                    MediaItem.Builder().setUri(uri).setMediaId("${reference.id}:occurrence-1").build())
            handle.player.addListener(object : Player.Listener {
                override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                    if (!playlistStarted && mediaItem?.mediaId == item.mediaId && handle.player.currentMediaItemIndex == 0) metadataValid = true
                    if (playlistStarted && mediaItem != null) playlistTransitions += handle.player.currentMediaItemIndex to mediaItem.mediaId
                }
                override fun onPlaybackStateChanged(state: Int) {
                    if (terminal) return
                    if (state == Player.STATE_READY && reference.pauseApplicable && !pauseScheduled) {
                        pauseScheduled = true
                        main.postDelayed({
                            if (!terminal && !seekStarted) {
                                handle.player.pause(); val before = handle.player.currentPosition
                                main.postDelayed({
                                    if (!terminal && !seekStarted) {
                                        val after = handle.player.currentPosition
                                        pauseValid = after >= before && after - before <= 20; handle.player.play()
                                    }
                                }, 150)
                            }
                        }, 100)
                    }
                    if (state != Player.STATE_ENDED) return
                    if (observer != null) handleNativeEnded(handle, observer, playlist)
                    else if (!seekStarted) {
                        firstEnd = handle.player.currentPosition
                        if (!comparison.fullReferenceMatches()) { finish("full_reference_mismatch"); return }
                        seekStarted = true; comparison.requestEpoch(reference.expectedSeekFrame())
                        handle.player.seekTo(reference.seekMs); handle.player.play()
                    } else if (!playlistStarted) {
                        secondEnd = handle.player.currentPosition; playlistStarted = true
                        comparison.requestEpoch(0, 2); handle.player.setMediaItems(playlist); handle.player.prepare(); handle.player.play()
                    } else finish("ended")
                }
                override fun onPlayerError(error: PlaybackException) {
                    captureDacError(error)
                    if (releasing) releaseFailure = error else finish("player_error:${error.errorCodeName}")
                }
            })
            handle.player.setMediaItem(item); handle.player.prepare(); handle.player.play()
            main.postDelayed(timeout, if (reference.trackerRepeatCount > 0) 150_000 else if (reference.renderedTracker) 75_000 else 30_000)
        } catch (error: Throwable) { captureDacError(error); finish("player_setup:${error.javaClass.simpleName}") }
    }
    private fun waitForEvidence(deadline: Long, action: () -> Boolean) {
        if (terminal) return
        val observer = nativeObserver ?: return
        observer.failure()?.let { finish("native_observer:$it"); return }
        if (action()) { evidencePending = false; return }
        if (SystemClock.elapsedRealtime() >= deadline) { finish("native_evidence_timeout"); return }
        main.postDelayed({ waitForEvidence(deadline, action) }, 20)
    }
    private fun handleNativeEnded(handle: UsbDacPlayback, observer: NativeValidationObserver, playlist: List<MediaItem>) {
        if (evidencePending) return
        evidencePending = true
        val stage = nativeStage
        if (stage == NativeStage.FULL) firstEnd = handle.player.currentPosition
        if (stage == NativeStage.SEEK) secondEnd = handle.player.currentPosition
        val deadline = SystemClock.elapsedRealtime() + 5000
        waitForEvidence(deadline) {
            when (stage) {
                NativeStage.FULL -> {
                    val full = observer.unique("single", 0) { it.occurrence.seekGeneration == 0L && it.eos } ?: return@waitForEvidence false
                    if (!observer.exactEpoch(full, 0)) { finish("native_full_reference_mismatch"); return@waitForEvidence true }
                    nativeFull = full; seekStarted = true; nativeStage = NativeStage.SEEK
                    comparison.requestEpoch(reference.expectedSeekFrame()); handle.player.seekTo(reference.seekMs); handle.player.play(); true
                }
                NativeStage.SEEK -> {
                    val full = checkNotNull(nativeFull)
                    val seek = observer.unique("single", 0) { it.occurrence.occurrenceToken == full.occurrence.occurrenceToken &&
                        it.occurrence.seekGeneration > full.occurrence.seekGeneration && it.eos } ?: return@waitForEvidence false
                    if (!observer.exactEpoch(seek, reference.expectedSeekFrame())) { finish("native_seek_reference_mismatch"); return@waitForEvidence true }
                    nativeSeek = seek; playlistStarted = true; nativeStage = NativeStage.PLAYLIST
                    comparison.requestEpoch(0, 2); handle.player.pause(); handle.player.setMediaItems(playlist); handle.player.prepare()
                    if (reference.id == "alac24-caf") awaitReadAheadThenPlay(handle, observer, SystemClock.elapsedRealtime() + 2000)
                    else handle.player.play()
                    true
                }
                NativeStage.PLAYLIST -> {
                    val first = observer.unique("playlist", 0) { it.occurrence.seekGeneration == 0L && it.eos } ?: return@waitForEvidence false
                    val second = observer.unique("playlist", 1) { it.occurrence.seekGeneration == 0L && it.eos } ?: return@waitForEvidence false
                    if (!observer.exactEpoch(first, 0) || !observer.exactEpoch(second, 0) ||
                        first.occurrence.occurrenceToken == second.occurrence.occurrenceToken ||
                        first.occurrence.queueOccurrenceToken == second.occurrence.queueOccurrenceToken ||
                        first.lastAcceptedOrder == null || second.firstAcceptedOrder == null || first.lastAcceptedOrder >= second.firstAcceptedOrder) {
                        finish("native_playlist_attribution_mismatch"); return@waitForEvidence true
                    }
                    playlistFirst = first; playlistSecond = second; nativeStage = NativeStage.PLAYLIST_SEEK
                    comparison.requestEpoch(reference.expectedSeekFrame()); handle.player.seekTo(1, reference.seekMs); handle.player.play(); true
                }
                NativeStage.PLAYLIST_SEEK -> {
                    val previous = checkNotNull(playlistSecond)
                    val seek = observer.unique("playlist", 1) { it.occurrence.queueOccurrenceToken == previous.occurrence.queueOccurrenceToken &&
                        it.occurrence.seekGeneration > previous.occurrence.seekGeneration && it.eos } ?: return@waitForEvidence false
                    if (!observer.exactEpoch(seek, reference.expectedSeekFrame())) { finish("native_playlist_seek_mismatch"); return@waitForEvidence true }
                    playlistSeek = seek
                    nativeKeyedValid = reference.id != "alac24-caf" ||
                        (readAheadObserved && observer.readAheadMatches(checkNotNull(playlistFirst).occurrence, previous.occurrence))
                    if (reference.renderedTracker && nativeKeyedValid) {
                        nativeStage = NativeStage.END_SEEK; endSeekOpenAttempts = comparison.openAttempts
                        comparison.requestEpoch(reference.frames)
                        handle.player.seekTo(1, (reference.frames.toLong() * 1000 / reference.sampleRate) + 1000); handle.player.play()
                    } else finish(if (nativeKeyedValid) "ended" else "native_read_ahead_unverified")
                    true
                }
                NativeStage.END_SEEK -> {
                    val previous = checkNotNull(playlistSeek)
                    val end = observer.unique("playlist", 1) { it.occurrence.queueOccurrenceToken == previous.occurrence.queueOccurrenceToken &&
                        it.occurrence.seekGeneration > previous.occurrence.seekGeneration && it.eos } ?: return@waitForEvidence false
                    endSeekPositionMs = handle.player.currentPosition
                    val expectedMs = reference.frames.toLong() * 1000 / reference.sampleRate
                    val empty = end.error == null && end.normalizedFrames == 0L && end.acceptedFrames == 0L && end.blocks == 0 &&
                        comparison.openAttempts == endSeekOpenAttempts && endSeekPositionMs?.let { it in expectedMs - 1..expectedMs + 1 } == true
                    nativeKeyedValid = nativeKeyedValid && empty
                    finish(if (empty) "ended" else "native_end_seek_mismatch"); true
                }
            }
        }
    }
    private fun awaitReadAheadThenPlay(handle: UsbDacPlayback, observer: NativeValidationObserver, deadline: Long) {
        if (terminal) return
        if (observer.hasReadAheadWitness()) { readAheadObserved = true; handle.player.play(); return }
        if (SystemClock.elapsedRealtime() >= deadline) { handle.player.play(); return }
        main.postDelayed({ awaitReadAheadThenPlay(handle, observer, deadline) }, 20)
    }
    private fun captureDacError(error: Throwable) {
        var cause: Throwable? = error; val seen = mutableSetOf<Throwable>()
        while (cause != null && seen.add(cause)) {
            if (cause is DacException) { dacErrorCode = cause.code.name; dacErrorDetail = cause.detail; return }
            cause = cause.cause
        }
    }
    fun cancel() { main.post { finish("cancelled") } }
    private fun finish(reason: String) {
        if (terminal) return
        terminal = true; main.removeCallbacks(timeout)
        val hardware = source as? FileFormatHardware
        val drained = if (hardware != null) hardware.observedDrain else comparison.drained
        hardware?.freezeDrainEvidence()
        var releaseDetail: String? = null
        try { releasing = true; playback?.release() } catch (error: Throwable) { releaseDetail = "release_failed:${error.javaClass.simpleName}" }
        finally { releasing = false; playback = null }
        releaseFailure?.let { releaseDetail = "release_failed:${it.errorCodeName}" }
        val observer = nativeObserver
        if (observer == null) { completeResult(reason, hardware, drained, null, releaseDetail == null, releaseDetail); return }
        awaitRetirement(observer, SystemClock.elapsedRealtime() + 5000) { retired ->
            completeResult(reason, hardware, drained, observer, retired, releaseDetail)
        }
    }
    private fun awaitRetirement(observer: NativeValidationObserver, deadline: Long, done: (Boolean) -> Unit) {
        val nothingStarted = observer.noSourceWasCreated() && !comparison.everOpened && (source as? FileFormatHardware)?.everOpened != true
        if (observer.sourceRetirementsComplete() || nothingStarted) {
            observer.stop()
            if (observer.isStopped()) { observer.channel.close(); done(true); return }
        }
        if (SystemClock.elapsedRealtime() >= deadline) { observer.stop(); done(false); return }
        main.postDelayed({ awaitRetirement(observer, deadline, done) }, 20)
    }
    private fun completeResult(reason: String, hardware: FileFormatHardware?, drained: Boolean?, observer: NativeValidationObserver?, observerRetired: Boolean, releaseDetail: String?) {
        val epochs = comparison.epochs()
        val seekFrame = reference.expectedSeekFrame()
        val seek = if (observer != null) nativeSeek?.let { observer.exactEpoch(it, seekFrame) } == true else epochs.any {
            it.startFrame == seekFrame && it.samples == (reference.frames - seekFrame).toLong() * reference.channels && it.error == null }
        val playlist = if (observer != null) playlistFirst != null && playlistSecond != null && playlistSeek != null && nativeKeyedValid else
            epochs.any { it.startFrame == 0 && it.repetitions == 2 && it.samples == reference.frames.toLong() * reference.channels * 2 && it.error == null } &&
                playlistTransitions == listOf(0 to "${reference.id}:occurrence-0", 1 to "${reference.id}:occurrence-1")
        val expectedDurationMs = (reference.frames.toLong() * 1000 + reference.sampleRate - 1) / reference.sampleRate
        val positionsValid = firstEnd?.let { it in (expectedDurationMs - 150).coerceAtLeast(0)..(expectedDurationMs + 150) } == true &&
            secondEnd?.let { it in (expectedDurationMs - 150).coerceAtLeast(0)..(expectedDurationMs + 150) } == true
        val retired = (if (hardware != null) hardware.retirementResolved else comparison.closed || !comparison.everOpened) && observerRetired
        val attenuated = comparison.attenuationRequested || (hardware?.attenuationRequested == true)
        val full = if (observer != null) nativeFull?.let { observer.exactEpoch(it, 0) } == true else comparison.fullReferenceMatches()
        val audit = outputAudit?.snapshot()
        val auditValid = !silent || (audit != null && audit.forbiddenAttempts == 0 && audit.compositionVerified &&
            audit.suppliedPcmFactories >= 2 && audit.nativeCoverage == coverageId())
        if (observer != null && !auditValid) nativeKeyedValid = false
        val retirementState = if (!observerRetired) "unresolved" else if (observer != null && observer.noSourceWasCreated() && !comparison.everOpened && hardware?.everOpened != true)
            "no_native_resources_started" else "completed"
        val evidence = observer?.evidence()?.put("read_ahead_observed", readAheadObserved)?.put("retirement_state", retirementState)
            ?.put("end_seek_position_ms", endSeekPositionMs)
            ?.put("guard_kind", if (silent) "factory_audit" else "selected_dac")
            ?.put("physical_factory_status", if (silent) "guarded_supplied_pcm_only" else "selected_dac")
            ?.put("factory_audit", audit?.let { JSONObject().put("run_token", it.runToken).put("supplied_pcm_factories", it.suppliedPcmFactories)
                .put("forbidden_attempts", it.forbiddenAttempts).put("physical_creation_evidence", it.physicalCreationEvidence).put("trusted_composition_identity_verified", it.compositionVerified)
                .put("native_coverage", it.nativeCoverage).put("events", org.json.JSONArray(it.events)) } ?: JSONObject.NULL)
        complete(Result(reason, full, seek, firstEnd, secondEnd, positionsValid, retired, drained, attenuated,
            pauseValid, playlist, metadataValid, dacErrorCode, dacErrorDetail, nativeKeyedValid, evidence, reference.pauseApplicable,
            if (observerRetired) null else "native source/decoder/observer retirement deadline", releaseDetail))
    }
}
