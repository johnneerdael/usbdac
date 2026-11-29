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
import dev.usbdac.formats.archive.ArchiveFormats
import dev.usbdac.media3.NativePcmObservationChannel
import dev.usbdac.player.OutputFactoryAudit
import dev.usbdac.player.UsbDacPlayback
import dev.usbdac.player.UsbDacPlayer
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** First/interior/last/EOF WV seeks; all epochs use the same normal Player. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class WavPackBoundaryPlayback(private val app: Context, private val reference: ReferenceCorpus.Case,
    private val complete: (JSONObject) -> Unit) {
    private val main = Handler(Looper.getMainLooper()); private val channel = NativePcmObservationChannel(UUID.randomUUID().toString())
    private val observer = NativeValidationObserver(reference, channel); private val target = ValidatingOutputSource(reference)
    // 4096/48000 seconds is displayed as 85 ms; 85 ms still selects frame 4080.
    // 86 ms is beyond the actual sample endpoint, followed by a backward seek.
    private val seekMs = listOf(1L, 40L, 85L, 86L, 40L); private val evidence = mutableListOf<JSONObject>()
    private var handle: UsbDacPlayback? = null; private var audit: OutputFactoryAudit? = null
    private var stage = -1; private var previous: NativeValidationObserver.EpochSummary? = null
    private var eofOpenAttemptsBefore: Int? = null
    private var eofPositionBefore: Long? = null
    private var waiting = false; private var terminal = false; private var releasing = false; private var releaseError = false
    private val timeout = Runnable { finish("deadline_exceeded") }
    fun start() {
        check(Looper.myLooper() == Looper.getMainLooper())
        try {
            val component = ArchiveFormats(channel, WavPackResolver.corrected(reference))
            val guard = OutputFactoryAudit.silentSuppliedPcm(channel.observerToken, target, component, "essential-wavpack-decoder-only:no-native-dsd-dop-iec-output")
            audit = guard
            val player = UsbDacPlayer.Builder(app).setPcmOutputSource(target).setPlaybackExtension(component).setOutputFactoryAudit(guard).build(); handle = player
            player.addNativePresentationWitness { observer.witness("boundary", it) }
            player.player.setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), false)
            player.player.addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(state: Int) { if (!terminal && state == Player.STATE_ENDED && !waiting) { waiting = true; awaitEpoch(SystemClock.elapsedRealtime() + 5000) } }
                override fun onPlayerError(error: PlaybackException) { if (releasing) releaseError = true else finish("player_error:${error.errorCodeName}") }
            })
            player.player.setMediaItem(MediaItem.Builder().setUri(Uri.fromFile(reference.file)).setMediaId("wv-boundary").build())
            player.player.prepare(); player.player.play(); main.postDelayed(timeout, 40000)
        } catch (error: Throwable) { finish("setup_failed:${error.javaClass.simpleName}") }
    }
    private fun awaitEpoch(deadline: Long) {
        if (terminal) return
        observer.failure()?.let { finish("observer_failed"); return }
        val prior = previous
        val epoch = observer.unique("boundary", 0) { it.eos && (prior == null && it.occurrence.seekGeneration == 0L ||
            prior != null && it.occurrence.occurrenceToken == prior.occurrence.occurrenceToken && it.occurrence.seekGeneration > prior.occurrence.seekGeneration) }
        if (epoch == null) {
            if (SystemClock.elapsedRealtime() >= deadline) { finish("boundary_evidence_timeout"); return }
            main.postDelayed({ awaitEpoch(deadline) }, 20); return
        }
        val frame = if (stage < 0) 0 else ((seekMs[stage] * reference.sampleRate + 999) / 1000).coerceAtMost(reference.frames.toLong()).toInt()
        val player = checkNotNull(handle).player
        val durationMs = reference.frames.toLong() * 1000 / reference.sampleRate
        if (frame == reference.frames && eofPositionBefore == null) {
            eofPositionBefore = player.currentPosition
            main.postDelayed({ awaitEpoch(deadline) }, 150)
            return
        }
        val eofOpensAfter = target.openAttempts
        val positionValid = player.duration == durationMs && player.currentPosition == durationMs &&
            (frame != reference.frames || eofPositionBefore == player.currentPosition)
        val valid = if (frame == reference.frames) epoch.eos && epoch.error == null && epoch.firstFrame == null &&
            epoch.normalizedFrames == 0L && epoch.acceptedFrames == 0L && epoch.blocks == 0 &&
            eofOpenAttemptsBefore != null && eofOpensAfter == eofOpenAttemptsBefore && positionValid else observer.exactEpoch(epoch, frame) && positionValid
        evidence += JSONObject().put("requested_ms", if (stage < 0) 0 else seekMs[stage]).put("expected_frame", frame)
            .put("epoch", epoch.occurrence.seekGeneration).put("actual_first_frame", epoch.firstFrame ?: JSONObject.NULL)
            .put("actual_end_frame", epoch.nextFrame ?: JSONObject.NULL).put("player_end_position_ms", handle?.player?.currentPosition ?: JSONObject.NULL)
            .put("player_duration_ms", player.duration).put("expected_public_duration_ms", durationMs)
            .put("eof_position_before_wait_ms", if (frame == reference.frames) eofPositionBefore else JSONObject.NULL)
            .put("normalized_frames", epoch.normalizedFrames)
            .put("accepted_frames", epoch.acceptedFrames).put("empty_eof", frame == reference.frames)
            .put("target_opens_before_eof", if (frame == reference.frames) eofOpenAttemptsBefore else JSONObject.NULL)
            .put("target_opens_after_eof", if (frame == reference.frames) eofOpensAfter else JSONObject.NULL).put("valid", valid)
        if (!valid) { finish("boundary_reference_mismatch"); return }
        previous = epoch; stage++; waiting = false; eofPositionBefore = null
        if (stage == seekMs.size) { finish("ended"); return }
        val nextFrame = ((seekMs[stage] * reference.sampleRate + 999) / 1000).coerceAtMost(reference.frames.toLong()).toInt()
        if (nextFrame == reference.frames) eofOpenAttemptsBefore = target.openAttempts
        target.requestEpoch(nextFrame); handle?.player?.seekTo(seekMs[stage]); handle?.player?.play()
    }
    fun cancel() { main.post { finish("cancelled") } }
    private fun finish(reason: String) {
        if (terminal) return
        terminal = true; main.removeCallbacks(timeout)
        try { releasing = true; handle?.release() } catch (_: Throwable) { releaseError = true } finally { releasing = false; handle = null }
        fun retire(deadline: Long) {
            if (observer.sourceRetirementsComplete() || (observer.noSourceWasCreated() && !target.everOpened)) {
                observer.stop()
                if (observer.isStopped()) {
                    val guard = audit?.snapshot(); val validGuard = guard != null && guard.compositionVerified && guard.forbiddenAttempts == 0 &&
                        guard.nativeCoverage == "essential-wavpack-decoder-only:no-native-dsd-dop-iec-output"
                    val retired = !releaseError && (!target.everOpened || target.closed) && observer.sourceRetirementsComplete()
                    val passed = reason == "ended" && evidence.size == 6 && evidence.all { it.optBoolean("valid") } && retired && validGuard
                    val native = observer.evidence(); channel.close()
                    complete(JSONObject().put("status", if (passed) "passed_software" else "failed").put("reason", reason)
                        .put("retirement_observed", retired).put("boundary_epochs", JSONArray(evidence)).put("native_evidence", native)); return
                }
            }
            if (SystemClock.elapsedRealtime() >= deadline) { observer.stop(); complete(JSONObject().put("status", "unresolved")
                .put("reason", "boundary_retirement_timeout").put("primary_outcome", reason).put("target_closed", target.closed).put("native_evidence", observer.evidence())); return }
            main.postDelayed({ retire(deadline) }, 20)
        }
        retire(SystemClock.elapsedRealtime() + 5000)
    }
}
