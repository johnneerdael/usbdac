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
import androidx.media3.datasource.DataSpec
import dev.usbdac.formats.archive.ArchiveFormats
import dev.usbdac.formats.archive.WavPackCompanionResult
import dev.usbdac.media3.NativePcmObservationChannel
import dev.usbdac.player.OutputFactoryAudit
import dev.usbdac.player.UsbDacPlayback
import dev.usbdac.player.UsbDacPlayer
import org.json.JSONObject
import java.util.UUID

/** Named local policy negatives and the explicitly separate main-only attempt. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class WavPackPolicyPlayback(private val app: Context, private val corpus: ReferenceCorpus.Corpus,
    private val kind: Kind, private val complete: (JSONObject) -> Unit) {
    enum class Kind { MISSING, WRONG_ASSOCIATION, TRUNCATED_FIRST, TRUNCATED_LAST, LATE_CORRUPT, READ_FAULT, MAIN_ONLY }
    private val main = Handler(Looper.getMainLooper())
    private val original = corpus.cases.single { it.id == "wv-i16-corrected" }
    private val reference = when (kind) {
        Kind.MAIN_ONLY -> original.copy(fidelity = "hybrid_without_correction", wavPackAssociation = null, wavPackPlanId = "wv-i16-main-only-plan-v1")
        Kind.LATE_CORRUPT -> original.copy(wavPackExpectedAssociationId = "wv-late-corrupt-v1")
        Kind.READ_FAULT -> original.copy(wavPackExpectedAssociationId = "wv-injected-read-fault-v1")
        else -> original
    }
    private val compareExact = kind != Kind.MAIN_ONLY
    private val target = ValidatingOutputSource(reference, compareExact)
    private val channel = NativePcmObservationChannel(UUID.randomUUID().toString())
    private val observer = NativeValidationObserver(reference, channel, compareExact = compareExact)
    private var playback: UsbDacPlayback? = null; private var audit: OutputFactoryAudit? = null
    private var terminal = false; private var releasing = false; private var releaseError = false; private var errorReason: String? = null
    private val timeout = Runnable { finish("deadline_exceeded") }
    private val reasons = setOf("missing_correction", "association_mismatch", "invalid_or_unsupported", "integrity_failure", "source_io")
    private fun corrected(name: String, expected: String, association: String): WavPackCompanionResult.Corrected =
        WavPackCompanionResult.Corrected(DataSpec(Uri.fromFile(corpus.wavPackAssets.getValue(name))), association,
            WavPackResolver.digest(original.mediaSha256), WavPackResolver.digest(expected))
    private fun selection(): WavPackCompanionResult = when (kind) {
        Kind.MISSING -> WavPackCompanionResult.Absent
        Kind.WRONG_ASSOCIATION -> corrected("i16-alternate.wvc", corpus.wavPackHashes.getValue("i16.wvc"), "wv-wrong-association-v1")
        Kind.TRUNCATED_FIRST -> corrected("i16-truncated-first.wvc", corpus.wavPackHashes.getValue("i16-truncated-first.wvc"), "wv-truncated-first-v1")
        Kind.TRUNCATED_LAST -> corrected("i16-truncated-last.wvc", corpus.wavPackHashes.getValue("i16-truncated-last.wvc"), "wv-truncated-last-v1")
        Kind.LATE_CORRUPT -> corrected("i16-late-corrupt.wvc", corpus.wavPackHashes.getValue("i16-late-corrupt.wvc"), "wv-late-corrupt-v1")
        Kind.READ_FAULT -> corrected("i16.wvc", corpus.wavPackHashes.getValue("i16.wvc"), "wv-injected-read-fault-v1")
        Kind.MAIN_ONLY -> WavPackCompanionResult.MainOnlyLossy("wv-i16-main-only-plan-v1")
    }
    fun start() {
        check(Looper.myLooper() == Looper.getMainLooper())
        try {
            val selected = selection(); val resolver = WavPackResolver(selected)
            val component = if (kind == Kind.READ_FAULT) WavPackDebugProbe.create(channel, resolver, "wv-injected-read-fault-v1",
                WavPackResolver.digest(corpus.wavPackHashes.getValue("i16.wvc")), 9552L) else ArchiveFormats(channel, resolver)
            if (component == null) { observer.stop(); channel.close(); complete(JSONObject().put("status", "not_run").put("reason", "debug_probe_unavailable")); return }
            val guard = OutputFactoryAudit.silentSuppliedPcm(channel.observerToken, target, component, "essential-wavpack-decoder-only:no-native-dsd-dop-iec-output")
            audit = guard
            val handle = UsbDacPlayer.Builder(app).setPcmOutputSource(target).setPlaybackExtension(component).setOutputFactoryAudit(guard).build(); playback = handle
            handle.addNativePresentationWitness { observer.witness("policy", it) }
            handle.player.setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), false)
            handle.player.addListener(object : Player.Listener {
                override fun onPlayerError(error: PlaybackException) {
                    if (releasing) { releaseError = true; return }
                    var cause: Throwable? = error; val seen = mutableSetOf<Throwable>()
                    while (cause != null && seen.add(cause)) {
                        val message = cause.message.orEmpty()
                        reasons.firstOrNull { message.contains(it) }?.let { if (errorReason == null) errorReason = it }
                        cause = cause.cause
                    }
                    finish("player_error")
                }
                override fun onPlaybackStateChanged(state: Int) { if (state == Player.STATE_ENDED) waitForEos(SystemClock.elapsedRealtime() + 5000) }
            })
            handle.player.setMediaItem(MediaItem.Builder().setUri(Uri.fromFile(original.file)).setMediaId("wv-policy").build())
            handle.player.prepare(); handle.player.play(); main.postDelayed(timeout, 30000)
        } catch (error: Throwable) { finish("setup_failed:${error.javaClass.simpleName}") }
    }
    private fun waitForEos(deadline: Long) {
        if (terminal) return
        if (observer.summary().any { it.eos }) { finish("ended"); return }
        if (SystemClock.elapsedRealtime() >= deadline) { finish("eos_evidence_timeout"); return }
        main.postDelayed({ waitForEos(deadline) }, 20)
    }
    fun cancel() { main.post { finish("cancelled") } }
    private fun finish(reason: String) {
        if (terminal) return
        terminal = true; main.removeCallbacks(timeout)
        // Snapshot the terminal drain before Player.release() can flush/reset the target.
        val drainedBeforeRelease = target.drained
        try { releasing = true; playback?.release() } catch (_: Throwable) { releaseError = true } finally { releasing = false; playback = null }
        fun retire(deadline: Long) {
            if (observer.sourceRetirementsComplete() || (observer.noSourceWasCreated() && !target.everOpened)) {
                observer.stop()
                if (observer.isStopped()) { publish(reason, drainedBeforeRelease); return }
            }
            if (SystemClock.elapsedRealtime() >= deadline) {
                observer.stop(); complete(JSONObject().put("status", "unresolved").put("reason", "retirement_timeout")
                    .put("primary_outcome", reason).put("drained_before_release", drainedBeforeRelease)
                    .put("target_opened", target.everOpened).put("target_closed", target.closed)
                    .put("accepted_frames", target.acceptedFrames).put("native_evidence", observer.evidence())); return
            }
            main.postDelayed({ retire(deadline) }, 20)
        }
        retire(SystemClock.elapsedRealtime() + 5000)
    }
    private fun publish(reason: String, drainedBeforeRelease: Boolean) {
        val epochs = observer.summary(); val auditState = audit?.snapshot()
        val guard = auditState != null && auditState.compositionVerified && auditState.forbiddenAttempts == 0 &&
            auditState.nativeCoverage == "essential-wavpack-decoder-only:no-native-dsd-dop-iec-output"
        val retired = !releaseError && (!target.everOpened || target.closed) && observer.sourceRetirementsComplete()
        val late = kind == Kind.LATE_CORRUPT || kind == Kind.READ_FAULT
        val reasonOk = when (kind) {
            Kind.MISSING -> errorReason == "missing_correction"
            Kind.WRONG_ASSOCIATION -> errorReason == "association_mismatch"
            Kind.TRUNCATED_FIRST, Kind.TRUNCATED_LAST -> errorReason in setOf("invalid_or_unsupported", "integrity_failure")
            Kind.LATE_CORRUPT -> errorReason == "integrity_failure"
            Kind.READ_FAULT -> errorReason == "source_io"
            Kind.MAIN_ONLY -> reason == "ended"
        }
        val prefix = epochs.singleOrNull()
        val prefixOk = if (late) prefix != null && prefix.firstFrame == 0L && prefix.nextFrame == 3072L &&
            prefix.normalizedFrames == 3072L && prefix.acceptedFrames == 3072L && !prefix.eos && prefix.error == null &&
            prefix.verifiedGroups == (0 until 6).map { it * 512L to 512 } && target.acceptedFrames == 3072L else true
        val preflightOk = if (kind in setOf(Kind.MISSING, Kind.WRONG_ASSOCIATION, Kind.TRUNCATED_FIRST, Kind.TRUNCATED_LAST))
            !target.everOpened && target.openAttempts == 0 && epochs.all { it.normalizedFrames == 0L && it.acceptedFrames == 0L } else true
        val lossyOk = kind != Kind.MAIN_ONLY || (prefix != null && prefix.eos && prefix.error == null && prefix.firstFrame == 0L && prefix.nextFrame == 4096L &&
            prefix.normalizedFrames == 4096L && prefix.acceptedFrames == 4096L && target.acceptedFrames == 4096L &&
            !target.fullReferenceMatches() && drainedBeforeRelease && observer.failure() == null)
        val passed = reasonOk && prefixOk && preflightOk && lossyOk && retired && guard
        val evidence = observer.evidence().put("factory_audit", auditState?.let { JSONObject().put("verified", it.compositionVerified)
            .put("forbidden_attempts", it.forbiddenAttempts).put("coverage", it.nativeCoverage) } ?: JSONObject.NULL)
        channel.close()
        val checks = JSONObject().put("reason_valid", reasonOk).put("prefix_valid", prefixOk).put("preflight_valid", preflightOk)
            .put("lossy_policy_valid", lossyOk).put("drained_before_release", drainedBeforeRelease)
            .put("reference_comparison_unavailable", !compareExact).put("full_reference_matches", target.fullReferenceMatches())
            .put("single_epoch", prefix != null).put("epoch_eos", prefix?.eos ?: JSONObject.NULL)
            .put("epoch_error", prefix?.error ?: JSONObject.NULL).put("first_frame", prefix?.firstFrame ?: JSONObject.NULL)
            .put("next_frame", prefix?.nextFrame ?: JSONObject.NULL).put("normalized_frames", prefix?.normalizedFrames ?: 0)
            .put("accepted_frames", prefix?.acceptedFrames ?: 0).put("target_accepted_frames", target.acceptedFrames)
            .put("observer_failure", observer.failure() ?: JSONObject.NULL).put("retirement_valid", retired).put("factory_guard_valid", guard)
        complete(JSONObject().put("status", if (!passed) "failed" else if (kind == Kind.MAIN_ONLY) "inconclusive" else "expected_rejection")
            .put("reason", if (kind == Kind.MAIN_ONLY && passed) "lossy_reference_unavailable" else reason).put("policy_check_passed", passed).put("error_reason", errorReason).put("policy", kind.name.lowercase())
            .put("expected_prefix_frames", if (late) 3072 else 0).put("accepted_frames", target.acceptedFrames)
            .put("no_affected_group_output", if (late) prefixOk else JSONObject.NULL).put("injected_fault", kind == Kind.READ_FAULT)
            .put("reference_comparison", if (compareExact) "exact_raw_words" else "unavailable_lossy_reference")
            .put("retirement_observed", retired).put("policy_checks", checks).put("native_evidence", evidence))
    }
}
