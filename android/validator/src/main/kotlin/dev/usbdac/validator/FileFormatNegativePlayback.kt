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
import androidx.media3.common.Tracks
import dev.usbdac.DacErrorCode
import dev.usbdac.DacException
import dev.usbdac.StreamRequest
import dev.usbdac.formats.essential.EssentialFormats
import dev.usbdac.formats.essential.NativeBackendFailure
import dev.usbdac.formats.openmpt.OpenMptFormats
import dev.usbdac.media3.NativePcmObservationChannel
import dev.usbdac.media3.OpenedOutput
import dev.usbdac.media3.OutputSource
import dev.usbdac.player.OutputFactoryAudit
import dev.usbdac.player.SourceDecisionStatus
import dev.usbdac.player.SourceProtectionException
import dev.usbdac.player.UsbDacPlayback
import dev.usbdac.player.UsbDacPlayer
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** Real unsupported WAV or synthetic signalled-protected input; neither may open the target. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class FileFormatNegativePlayback(private val app: Context, private val input: File,
    private val protectedCase: ReferenceCorpus.Case? = null, private val trackerCase: ReferenceCorpus.Case? = null, private val complete: (Result) -> Unit) {
    data class Result(val expectedRejection: Boolean, val errorCode: Int?, val attemptedTargetOpens: Int,
        val released: Boolean, val outcome: String, val tracks: List<NegativeTrack>, val nativeEvidence: JSONObject? = null)
    private val main = Handler(Looper.getMainLooper())
    private var playback: UsbDacPlayback? = null
    private var observer: NativeValidationObserver? = null
    private var audit: OutputFactoryAudit? = null
    private var finished = false
    private var releasing = false
    private var releaseError = false
    private var protectedError = false
    private var protectedDecision = false
    private var trackerUnqualified = false
    private var opens = 0
    private var tracks: List<NegativeTrack> = emptyList()
    private val timeout = Runnable { finish(null, "timeout") }
    private val source = object : OutputSource {
        override fun open(request: StreamRequest): OpenedOutput { opens++; throw DacException(DacErrorCode.UNSUPPORTED, "negative target rejects every open") }
        override fun close(output: OpenedOutput) = output.output.close()
        override fun takeLookAgain() = false
        override fun setVolumeMultiplier(multiplier: Float) = Unit
    }
    fun start() {
        check(Looper.myLooper() == Looper.getMainLooper())
        try {
            val builder = UsbDacPlayer.Builder(app).setPcmOutputSource(source)
            protectedCase?.let { reference ->
                val token = UUID.randomUUID().toString()
                val channel = NativePcmObservationChannel(token)
                observer = NativeValidationObserver(reference, channel)
                val component = EssentialFormats(channel)
                audit = OutputFactoryAudit.silentSuppliedPcm(token, source, component, "essential-decoder-only:no-native-dsd-dop-iec-output")
                builder.setPlaybackExtension(component).setOutputFactoryAudit(checkNotNull(audit))
            }
            trackerCase?.let { reference ->
                val token = UUID.randomUUID().toString(); val channel = NativePcmObservationChannel(token)
                observer = NativeValidationObserver(reference, channel)
                val component = OpenMptFormats(channel)
                audit = OutputFactoryAudit.silentSuppliedPcm(token, source, component, "essential-wavpack-openmpt-render-only:no-native-dsd-dop-iec-output")
                builder.setPlaybackExtension(component).setOutputFactoryAudit(checkNotNull(audit))
            }
            val handle = builder.build(); playback = handle
            handle.player.setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), false)
            handle.player.addListener(object : Player.Listener {
                override fun onTracksChanged(value: Tracks) {
                    tracks = value.groups.filter { it.type == C.TRACK_TYPE_AUDIO }.flatMap { group ->
                        (0 until group.length).map { index -> val format = group.getTrackFormat(index)
                            NegativeTrack(format.channelCount, group.getTrackSupport(index), group.isTrackSelected(index), format.sampleMimeType) }
                    }
                }
                override fun onPlayerError(error: PlaybackException) {
                    if (releasing) { releaseError = true; return }
                    var cause: Throwable? = error; val seen = mutableSetOf<Throwable>()
                    while (cause != null && seen.add(cause)) {
                        if (cause is SourceProtectionException) protectedError = true
                        if (cause is NativeBackendFailure && cause.reason == "profile_unqualified") trackerUnqualified = true
                        cause = cause.cause
                    }
                    protectedDecision = handle.signalPath.value.lastSourceDecision?.status == SourceDecisionStatus.PROTECTED
                    finish(error.errorCode, "player_error")
                }
                override fun onPlaybackStateChanged(state: Int) { if (state == Player.STATE_ENDED) finish(null, "ended") }
            })
            handle.player.setMediaItem(MediaItem.fromUri(Uri.fromFile(input)))
            handle.player.prepare(); handle.player.play(); main.postDelayed(timeout, 20_000)
        } catch (error: Throwable) { finish(null, "setup_failed:${error.javaClass.simpleName}") }
    }
    fun cancel() { main.post { finish(null, "cancelled") } }
    private fun finish(code: Int?, outcome: String) {
        if (finished) return
        finished = true; main.removeCallbacks(timeout)
        val released = try { releasing = true; playback?.release(); !releaseError } catch (_: Throwable) { false } finally { releasing = false; playback = null }
        val current = observer
        if (current == null) { finishResult(code, outcome, released, null, true); return }
        awaitRetirement(current, SystemClock.elapsedRealtime() + 5000) { retired -> finishResult(code, outcome, released, current, retired) }
    }
    private fun awaitRetirement(current: NativeValidationObserver, deadline: Long, done: (Boolean) -> Unit) {
        val nothingStarted = current.noSourceWasCreated() && opens == 0
        if (current.sourceRetirementsComplete() || nothingStarted) {
            current.stop(); if (current.isStopped()) { current.channel.close(); done(true); return }
        }
        if (SystemClock.elapsedRealtime() >= deadline) { current.stop(); done(false); return }
        main.postDelayed({ awaitRetirement(current, deadline, done) }, 20)
    }
    private fun finishResult(code: Int?, outcome: String, released: Boolean, current: NativeValidationObserver?, retired: Boolean) {
        val expectedFormat = code in setOf(PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED, PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES)
        val unselected = outcome == "ended" && NegativeTrackEvidence.unsupportedAndUnselected(tracks)
        val auditSnapshot = audit?.snapshot()
        val protectedExpected = protectedCase != null && protectedError && protectedDecision && auditSnapshot != null && auditSnapshot.forbiddenAttempts == 0 &&
            auditSnapshot.compositionVerified && auditSnapshot.nativeCoverage == "essential-decoder-only:no-native-dsd-dop-iec-output"
        val trackerExpected = trackerCase != null && trackerUnqualified && auditSnapshot != null && auditSnapshot.compositionVerified && auditSnapshot.forbiddenAttempts == 0 &&
            auditSnapshot.nativeCoverage == "essential-wavpack-openmpt-render-only:no-native-dsd-dop-iec-output"
        val expected = if (trackerCase != null) trackerExpected else if (protectedCase != null) protectedExpected else expectedFormat || unselected
        val evidence = current?.evidence()?.put("output_factory_audit", auditSnapshot?.let { snapshot -> JSONObject()
            .put("run_token", snapshot.runToken).put("supplied_pcm_factories", snapshot.suppliedPcmFactories)
            .put("forbidden_attempts", snapshot.forbiddenAttempts).put("physical_creation_evidence", snapshot.physicalCreationEvidence).put("trusted_composition_identity_verified", snapshot.compositionVerified)
            .put("native_coverage", snapshot.nativeCoverage).put("events", org.json.JSONArray(snapshot.events)) })
        complete(Result(expected && opens == 0 && released && retired, code, opens, released && retired,
            if (trackerExpected) "tracker_profile_unqualified" else if (protectedExpected) "protected_preflight" else if (expectedFormat) "expected_error" else if (unselected) "unsupported_unselected" else outcome,
            tracks, evidence))
    }
}
