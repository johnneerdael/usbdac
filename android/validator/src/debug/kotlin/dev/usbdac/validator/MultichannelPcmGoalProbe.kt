package dev.usbdac.validator

import android.app.Activity
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.ExoPlaybackException
import dev.usbdac.*
import dev.usbdac.formats.essential.EssentialFormats
import dev.usbdac.formats.essential.DebugSourceCloseProbe
import dev.usbdac.media3.*
import dev.usbdac.player.OutputFactoryAudit
import dev.usbdac.player.UsbDacPlayback
import dev.usbdac.player.UsbDacPlayer
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject

/** Explicit shell-only debug goal: generated input, normal configured player, bounded PCM target. */
@OptIn(UnstableApi::class)
class MultichannelPcmGoalProbe : Activity() {
    private data class Case(val name: String, val mask: Int, val channels: Int, val flac: Boolean, val bytes: ByteArray,
        val frameCount: Int = MultichannelFlacGoalInput.FRAME_COUNT, val rawOracle: Boolean = false)
    private val main = Handler(Looper.getMainLooper())
    private val runId = UUID.randomUUID().toString()
    private val results = JSONArray()
    private var playback: UsbDacPlayback? = null
    private var output: MemoryOutput? = null
    private var audit: OutputFactoryAudit? = null
    private var index = 0; private var terminal = false; private var observedMask: Int? = null; private var offeredMask: Int? = null; private var audioSelected = false
    private var wasPlaying = false; private var maxPositionMs = 0L; private var trackGenerationBefore = 0L; private var repeatTransitions = 0
    private val playlistTransitions = mutableListOf<Int>(); private val selectedMasks = mutableMapOf<Int, Int>(); private var sawNativeDecoder = false
    private var pauseStarted = false; private var pauseValid = false
    private var pauseAcknowledged = false; private var pauseSameOutput = false
    private var pauseBeforePosition: Long? = null; private var pauseAfterPosition: Long? = null
    private var pauseBeforeFrames: Long? = null; private var pauseAfterFrames: Long? = null
    private var seekStarted = false; private var seekBaselineFrames = 0L
    private var rebindRequested = false; private var rebindFramesBefore = 0L; private val sourceCreations = java.util.concurrent.atomic.AtomicInteger()
    private var rebindBufferedMs = -1L; private val rebindTargetMs = 4500L
    private val transitionEvents = JSONArray()
    private lateinit var cases: List<Case>
    private lateinit var mode: String
    private var seekFile: java.io.File? = null
    private var sourceCloseProbe: DebugSourceCloseProbe? = null
    private val timeout = Runnable { finishResult("deadline_exceeded") }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent.action != ACTION) { finish(); return }
        mode = intent.getStringExtra("mode") ?: "direct"
        if (mode !in setOf("direct", "android", "wrong", "wrongmap", "legacy", "invalid", "uppercase", "untagged", "seek", "initialseek", "repeat", "cancel", "closefail", "playlist", "layoutswitch", "pause", "dts", "dtsedge", "dtsgenuine", "dtsgenuine_stereo", "dtsgenuine_stereoext", "dtsstereo", "dtsstereoext", "dtscoincidence", "dtsdelayed", "rebind", "rebind_preopen")) { finishResult("invalid_mode"); return }
        val masks = listOf(0x003f, 0x060f, 0x063f)
        cases = try { when (mode) {
            "wrong", "wrongmap", "legacy", "seek", "initialseek", "repeat", "cancel", "closefail" -> listOf(makeCase(0x003f, false))
            "invalid" -> {
                val field = "WAVEFORMATEXTENSIBLE_CHANNEL_MASK="
                val comments = when (intent.getStringExtra("variant") ?: "trailing") {
                    "trailing" -> listOf((field + "0x003f ").toByteArray())
                    "duplicate" -> listOf((field + "0x003f").toByteArray(), (field.lowercase() + "0x003f").toByteArray())
                    "population" -> listOf((field + "0x063f").toByteArray())
                    "zero" -> listOf((field + "0x0").toByteArray())
                    "nul" -> listOf((field + "0x003f").toByteArray() + byteArrayOf(0))
                    else -> throw IllegalArgumentException("unknown FLAC negative")
                }
                listOf(Case("invalid.flac", 0x003f, 6, true, MultichannelFlacGoalInput.create(6, comments)))
            }
            "uppercase" -> listOf(Case("uppercase.flac", 0x060f, 6, true, MultichannelFlacGoalInput.create(6, listOf("waveformatextensible_channel_mask=0X060F".toByteArray()))))
            "untagged" -> listOf(Case("untagged.flac", 0x003f, 6, true, MultichannelFlacGoalInput.untagged(6)))
            "playlist" -> listOf(makeCase(0x003f, false), makeCase(0x003f, true), makeCase(0x003f, false))
            "layoutswitch" -> listOf(makeCase(0x003f, false), makeCase(0x060f, false))
            "pause", "rebind_preopen" -> listOf(Case("pause.wav", 0x003f, 6, false, wave(6, 0x003f, 4800), 4800))
            "rebind" -> listOf(Case("rebind.wav", 0x003f, 6, false, wave(6, 0x003f, 240000), 240000))
            "dts", "dtsedge" -> {
                val channels = intent.getIntExtra("channels", 6); require(channels in setOf(6, 8)); val mask = if (channels == 8) 0x063f else 0x003f
                val bytes = wavePayload(channels, mask, dtsPayload(intent.getStringExtra("packing") ?: "BE16", intent.getIntExtra("offset", 0), mode == "dtsedge"))
                listOf(Case("carrier.wav", mask, channels, false, bytes, (bytes.size - 68) / (channels * 4)))
            }
            "dtsstereo", "dtsstereoext" -> stereoWave(dtsPayload(intent.getStringExtra("packing") ?: "BE16", intent.getIntExtra("offset", 0), false), mode == "dtsstereoext").let { listOf(Case("carrier-stereo.wav", 3, 2, false, it, (it.size - (if (mode == "dtsstereoext") 68 else 44)) / 4)) }
            "dtscoincidence" -> {
                val bytes = wave(6, 0x003f, MultichannelFlacGoalInput.FRAME_COUNT)
                val invalid = dtsPayload(intent.getStringExtra("packing") ?: "BE16", 0, false, invalid = true)
                invalid.copyInto(bytes, 68)
                listOf(Case("coincidence.wav", 0x003f, 6, false, bytes, rawOracle = true))
            }
            "dtsdelayed" -> {
                val bytes = wave(6, 0x003f, 3000)
                dtsPayload("BE16", 0, false).copyInto(bytes, 68 + 65536)
                listOf(Case("delayed.wav", 0x003f, 6, false, bytes, 3000, rawOracle = true))
            }
            "dtsgenuine", "dtsgenuine_stereo", "dtsgenuine_stereoext" -> {
                val name = intent.getStringExtra("dts_file") ?: throw IllegalArgumentException("missing DTS input")
                require(name.startsWith("dts-goal-") && name.matches(Regex("[A-Za-z0-9._-]{1,100}")))
                val transient = java.io.File(cacheDir, name).canonicalFile
                require(transient.parentFile == cacheDir.canonicalFile && transient.isFile && transient.length() in 192L..32768L)
                val payload = transient.readBytes()
                require(payload.size in 192..32768 && sha(payload) == intent.getStringExtra("dts_sha"))
                check(transient.delete()) { "Could not remove transient DTS input" }
                if (mode != "dtsgenuine") {
                    val extensible = mode == "dtsgenuine_stereoext"
                    stereoWave(payload, extensible).let { listOf(Case("genuine-stereo.wav", 3, 2, false, it, (it.size - (if (extensible) 68 else 44)) / 4)) }
                } else {
                    val channels = intent.getIntExtra("channels", 6); require(channels in setOf(6, 8)); val mask = if (channels == 8) 0x063f else 0x003f
                    wavePayload(channels, mask, payload).let { listOf(Case("genuine.wav", mask, channels, false, it, (it.size - 68) / (channels * 4))) }
                }
            }
            else -> masks.flatMap { listOf(makeCase(it, false), makeCase(it, true)) }
        } } catch (error: Exception) { finishResult("input:${error.javaClass.simpleName}"); return }
        val inputs = cases.associate { it.name to it.bytes }
        val factory = DataSource.Factory {
            val creation = sourceCreations.incrementAndGet()
            val inner = ByteArrayDataSource(ByteArrayDataSource.UriResolver { uri ->
                val bytes = inputs[uri.lastPathSegment] ?: throw java.io.IOException("unknown goal input")
                if (mode.startsWith("rebind") && creation > 1) bytes.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() } else bytes
            })
            if (!mode.startsWith("rebind")) inner else object : DataSource by inner {
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    try { Thread.sleep(2) } catch (error: InterruptedException) { Thread.currentThread().interrupt(); throw java.io.IOException("goal read interrupted", error) }
                    return inner.read(buffer, offset, minOf(length, 1024))
                }
            }
        }
        val component = if (mode in setOf("seek", "initialseek")) DebugSourceCloseProbe().also { sourceCloseProbe = it }.component else EssentialFormats()
        try {
            val builder = UsbDacPlayer.Builder(this).setPlaybackExtension(component)
            if (mode in setOf("seek", "initialseek")) seekFile = java.io.File.createTempFile("multichannel-seek-", ".wav", cacheDir).also { it.writeBytes(cases.single().bytes) }
            else builder.setDataSourceFactory(factory)
            if (mode in setOf("direct", "wrong", "wrongmap", "invalid", "uppercase", "untagged", "seek", "initialseek", "repeat", "cancel", "closefail", "playlist", "layoutswitch", "pause", "dts", "dtsedge", "dtsgenuine", "dtsgenuine_stereo", "dtsgenuine_stereoext", "dtsstereo", "dtsstereoext", "dtscoincidence", "dtsdelayed", "rebind", "rebind_preopen")) {
                val target = MemoryOutput({ cases[index] }, mode); output = target
                val guard = OutputFactoryAudit.silentSuppliedPcm(UUID.randomUUID().toString(), target, component, "multichannel-layout-goal")
                audit = guard; builder.setPcmOutputSource(target).setOutputFactoryAudit(guard)
            } else if (mode == "legacy") {
                val target = MemoryOutput({ cases[index] }, mode); output = target
                builder.setPcmOutputSource(object : OutputSource {
                    override fun open(request: StreamRequest): OpenedOutput { target.legacyOpens++; throw IllegalStateException("legacy output must not open") }
                    override fun close(output: OpenedOutput) = Unit
                    override fun takeLookAgain() = false
                    override fun setVolumeMultiplier(multiplier: Float) = Unit
                })
            }
            val handle = builder.build(); playback = handle
            handle.player.addListener(object : Player.Listener {
                override fun onTracksChanged(tracks: Tracks) {
                    audioSelected = tracks.isTypeSelected(C.TRACK_TYPE_AUDIO)
                    for (group in tracks.groups) for (i in 0 until group.length) {
                        val format = group.getTrackFormat(i)
                        if (format.sampleMimeType?.startsWith("audio/") == true && format.channelCount == cases[index].channels) {
                            offeredMask = format.channelMask
                            if (group.isTrackSelected(i)) { observedMask = format.channelMask; selectedMasks[index] = format.channelMask }
                        }
                    }
                }
                override fun onIsPlayingChanged(isPlaying: Boolean) { if (isPlaying) wasPlaying = true }
                override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                    if (!terminal && transitionEvents.length() < 64) transitionEvents.put(JSONObject()
                        .put("index", handle.player.currentMediaItemIndex).put("reason", reason)
                        .put("elapsed_ns", android.os.SystemClock.elapsedRealtimeNanos())
                        .put("accepted_frames", output?.frames ?: 0))
                    if (!terminal && mode in setOf("playlist", "layoutswitch") && mediaItem != null) {
                        index = playback!!.player.currentMediaItemIndex; playlistTransitions += index
                    }
                    if (!terminal && mode == "repeat" && reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT && ++repeatTransitions == 2) {
                        playback?.player?.repeatMode = Player.REPEAT_MODE_OFF
                        playback?.player?.pause()
                        completeCase()
                    }
                }
                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (!terminal && playbackState == Player.STATE_ENDED) {
                        if (mode == "seek" && !seekStarted) {
                            val target = output
                            if (observedMask != 0x00fc || target == null || target.frames != MultichannelFlacGoalInput.FRAME_COUNT.toLong() || target.mismatch != 0L) {
                                finishResult("seek_baseline_failed"); return
                            }
                            seekBaselineFrames = target.frames; seekStarted = true; target.requestSeek(48)
                            playback!!.player.seekTo(1); playback!!.player.play(); return
                        }
                        if (mode == "legacy" && offeredMask == 0x00fc && !audioSelected && output?.legacyOpens == 0) finishResult("legacy_refused_before_open")
                        else if (mode == "untagged" && !audioSelected && output?.opens == 0 && playback?.signalPath?.value?.lastSourceDecision?.status == dev.usbdac.player.SourceDecisionStatus.UNQUALIFIED)
                            finishResult("untagged_native_unqualified_before_output")
                        else if (mode in setOf("dtsstereo", "dtsstereoext", "dtsgenuine_stereo", "dtsgenuine_stereoext") && !audioSelected && output?.opens == 0 && expectedDtsDetail()?.let { playback?.signalPath?.value?.lastSourceDecision?.reason?.contains(it) } == true)
                            finishResult("stereo_carrier_diagnosed_before_typed_output")
                        else completeCase()
                    }
                }
                override fun onPlayerError(error: PlaybackException) {
                    if (terminal) return
                    val causes = generateSequence(error as Throwable?) { it.cause }.take(16).toList()
                    val chain = causes.mapNotNull { it.message }.joinToString(" | ")
                    val exo = causes.filterIsInstance<ExoPlaybackException>().firstOrNull()
                    results.put(JSONObject().put("event", "player_error").put("error_code", error.errorCodeName)
                        .put("elapsed_ns", android.os.SystemClock.elapsedRealtimeNanos())
                        .put("renderer_index", exo?.rendererIndex ?: JSONObject.NULL)
                        .put("renderer_name", exo?.rendererName ?: JSONObject.NULL)
                        .put("current_index", handle.player.currentMediaItemIndex)
                        .put("position_ms", handle.player.currentPosition).put("buffered_ms", handle.player.bufferedPosition)
                        .put("accepted_frames", output?.frames ?: 0)
                        .put("cause_count", causes.size).put("cause_chain_truncated", causes.lastOrNull()?.cause != null))
                    causes.forEachIndexed { causeIndex, cause -> results.put(JSONObject().put("event", "error_cause")
                        .put("cause_index", causeIndex).put("type", cause.javaClass.name)
                        .put("message", cause.message?.replace(Regex("(?:file:)?/[^ ]+"), "<path>")?.take(512) ?: JSONObject.NULL)) }
                    if (mode == "invalid" && output?.opens == 0 && chain.contains("FLAC", ignoreCase = true) && chain.contains("mask", ignoreCase = true))
                        finishResult("invalid_tag_refused_before_output")
                    else if (mode == "wrongmap" && output?.opens == 1 && output?.closes == 1 && output?.frames == 0L && chain.contains("Invalid mapped output"))
                        finishResult("wrong_wire_map_refused_before_write")
                    else if (mode in setOf("dts", "dtsgenuine") && output?.opens == 0 && expectedDtsDetail()?.let { chain.contains(it) } == true) {
                        results.put(JSONObject().put("refusal", chain.take(512))); finishResult("dts_carrier_refused_before_output")
                    } else if (mode == "dtsedge" && output?.opens == 0 && chain.contains("DTS payload indeterminate")) {
                        results.put(JSONObject().put("refusal", chain.take(512))); finishResult("dts_indeterminate_before_output")
                    } else if (mode == "rebind" && rebindRequested && rebindFramesBefore > 0 && rebindBufferedMs < rebindTargetMs && sourceCreations.get() == 1 && output?.opens == 1 && output?.mismatch == 0L && chain.contains("PCM layout rebind requires same owner") && chain.contains("Stock DataSpec reposition refused: position=${68L + rebindTargetMs * 48 * 24} ")) {
                        results.put(JSONObject().put("refusal", chain.take(512)).put("accepted_before_seek_request", rebindFramesBefore)
                            .put("seek_target_ms", rebindTargetMs).put("buffered_before_seek_ms", rebindBufferedMs)
                            .put("expected_data_spec_position", 68L + rebindTargetMs * 48 * 24)
                            .put("accepted_before_failure", output?.frames ?: 0)); finishResult("changed_owner_refused_before_reopen")
                    } else if (mode == "rebind_preopen" && sourceCreations.get() > 1 && output?.opens == 0 && chain.contains("Source PCM layout evidence unavailable")) {
                        results.put(JSONObject().put("refusal", chain.take(512))); finishResult("changed_owner_refused_before_output")
                    }
                    else finishResult("player_error:${error.errorCodeName}")
                }
            })
            main.postDelayed(timeout, 90_000); main.post(progress); playCase()
        } catch (error: Exception) { finishResult("setup:${error.javaClass.simpleName}") }
    }
    private fun playCase() {
        observedMask = null; offeredMask = null; audioSelected = false; wasPlaying = false; maxPositionMs = 0
        trackGenerationBefore = playback!!.signalPath.value.audioTrackGeneration
        val repetitions = when (mode) { "repeat", "layoutswitch" -> 2; "playlist" -> 3; else -> 1 }
        output?.begin(cases[index], mode == "wrong", if (mode == "initialseek") 48 else 0, repetitions)
        val uri = seekFile?.let(Uri::fromFile) ?: Uri.parse("memory:///" + cases[index].name)
        val item = MediaItem.Builder().setUri(uri).setMediaId(cases[index].name).build()
        if (mode in setOf("playlist", "layoutswitch")) playback!!.player.setMediaItems(cases.map {
            MediaItem.Builder().setUri(Uri.parse("memory:///" + it.name)).setMediaId(it.name).build()
        }) else if (mode == "initialseek") playback!!.player.setMediaItem(item, 1L) else if (mode == "rebind_preopen") playback!!.player.setMediaItem(item, 90L) else playback!!.player.setMediaItem(item)
        if (mode == "repeat") playback!!.player.repeatMode = Player.REPEAT_MODE_ONE
        playback!!.player.prepare(); playback!!.player.play()
        if (mode == "cancel") awaitCancelOpen(System.nanoTime() + 5_000_000_000L)
    }
    private fun awaitCancelOpen(deadline: Long) {
        if (terminal) return
        if (output?.opens == 1) finishResult("cancelled_after_open")
        else if (System.nanoTime() >= deadline) finishResult("cancel_open_timeout")
        else main.postDelayed({ awaitCancelOpen(deadline) }, 20)
    }
    private fun completeCase() {
        val item = cases[index]; val actual = output
        val expectedMask = androidMask(item.mask)
        val report = playback!!.signalPath.value
        maxPositionMs = maxOf(maxPositionMs, playback!!.player.currentPosition)
        val repetitions = when (mode) { "repeat", "layoutswitch" -> 2; "playlist" -> 3; else -> 1 }
        val expectedFrames = (item.frameCount - if (mode in setOf("seek", "initialseek")) 48 else 0) * repetitions
        val exact = actual?.let { it.frames == expectedFrames.toLong() && it.mismatch == 0L } ?: false
        val nativeProof = !item.flac || (report.decoderName?.startsWith("FFmpeg 9.1") == true && report.nativeLayoutOccurrence != null &&
            report.nativePcmLayout?.let { PcmLayouts.androidMask(it) == expectedMask } == true)
        val passed = observedMask == expectedMask && (mode in setOf("playlist", "layoutswitch") || nativeProof) && when (mode) {
            "direct", "uppercase", "seek", "initialseek", "repeat", "closefail", "pause", "dtscoincidence", "dtsdelayed" -> exact && (mode != "seek" || (seekStarted && seekBaselineFrames == MultichannelFlacGoalInput.FRAME_COUNT.toLong() && actual?.seekResetObserved == true)) &&
                (mode != "repeat" || repeatTransitions == 2) && (mode != "pause" || pauseValid) &&
                (mode !in setOf("dtscoincidence", "dtsdelayed") || report.lastSourceDecision?.reason?.contains("DTS prefix clear") == true)
            "playlist", "layoutswitch" -> exact && playlistTransitions == cases.indices.toList() &&
                selectedMasks == cases.indices.associateWith { androidMask(cases[it].mask) } && (mode != "playlist" || sawNativeDecoder)
            "wrong" -> actual != null && actual.frames == MultichannelFlacGoalInput.FRAME_COUNT.toLong() && actual.mismatch > 0
            "android" -> wasPlaying && maxPositionMs > 0 && report.audioTrackGeneration > trackGenerationBefore &&
                report.audioTrackEncoding != null && report.audioTrackSampleRate == 48000 && report.audioTrackChannelConfig == expectedMask
            else -> false
        }
        results.put(JSONObject().put("case", item.name).put("wave_mask", item.mask).put("expected_android_mask", expectedMask)
            .put("observed_format_mask", observedMask ?: JSONObject.NULL).put("frames", actual?.frames ?: JSONObject.NULL)
            .put("producer_handoff_exact", if (actual != null) exact else JSONObject.NULL).put("wrong_reference_detected", if (mode == "wrong") actual?.mismatch ?: 0 else JSONObject.NULL)
            .put("requested_pcm_bits", 32).put("actual_audio_track_encoding", report.audioTrackEncoding ?: JSONObject.NULL)
            .put("android_conversion_observed", if (mode == "android" && report.audioTrackEncoding != null) report.audioTrackEncoding != C.ENCODING_PCM_32BIT else JSONObject.NULL)
            .put("actual_audio_track_rate", report.audioTrackSampleRate ?: JSONObject.NULL).put("source_sha256", sha(item.bytes))
            .put("source_decision", report.lastSourceDecision?.reason ?: JSONObject.NULL)
            .put("dts_check_scope", if (!item.flac) "bounded_source_prefix_only" else JSONObject.NULL)
            .put("dts_whole_stream_exclusion_claimed", false)
            .put("source_layout", report.sourcePcmLayout?.let { JSONArray(it.orderedChannels.map { channel -> channel.position.name }) } ?: JSONObject.NULL)
            .put("producer_layout", report.producerPcmLayout?.let { JSONArray(it.orderedChannels.map { channel -> channel.position.name }) } ?: JSONObject.NULL)
            .put("wire_layout", report.wirePcmLayout?.let { JSONArray(it.orderedChannels.map { channel -> channel.position.name }) } ?: JSONObject.NULL)
            .put("wire_to_input", report.wireToInput?.let { JSONArray(it) } ?: JSONObject.NULL)
            .put("audio_track_generation", report.audioTrackGeneration).put("actual_audio_track_mask", report.audioTrackChannelConfig ?: JSONObject.NULL)
            .put("playing_observed", wasPlaying).put("position_ms", maxPositionMs)
            .put("repeat_transitions", repeatTransitions).put("expected_frames", expectedFrames)
            .put("seek_baseline_frames", if (mode == "seek") seekBaselineFrames else JSONObject.NULL)
            .put("seek_output_reset_observed", if (mode == "seek") actual?.seekResetObserved ?: false else JSONObject.NULL)
            .put("pause_stable", if (mode == "pause") pauseValid else JSONObject.NULL)
            .put("pause_acknowledged", if (mode == "pause") pauseAcknowledged else JSONObject.NULL)
            .put("pause_same_output", if (mode == "pause") pauseSameOutput else JSONObject.NULL)
            .put("pause_position_before_ms", if (mode == "pause") pauseBeforePosition ?: JSONObject.NULL else JSONObject.NULL)
            .put("pause_position_after_ms", if (mode == "pause") pauseAfterPosition ?: JSONObject.NULL else JSONObject.NULL)
            .put("pause_presented_before", if (mode == "pause") pauseBeforeFrames ?: JSONObject.NULL else JSONObject.NULL)
            .put("pause_presented_after", if (mode == "pause") pauseAfterFrames ?: JSONObject.NULL else JSONObject.NULL)
            .put("playlist_transitions", JSONArray(playlistTransitions)).put("native_decoder_observed", sawNativeDecoder)
            .put("native_layout_mask", report.nativePcmLayout?.let { PcmLayouts.androidMask(it) } ?: JSONObject.NULL)
            .put("native_original_layout", report.nativePcmLayout?.let { JSONArray(it.orderedChannels.map { channel -> channel.position.name }) } ?: JSONObject.NULL)
            .put("native_layout_occurrence", report.nativeLayoutOccurrence ?: JSONObject.NULL)
            .put("formula", MultichannelFlacGoalInput.FORMULA_VERSION).put("passed", passed))
        if (!passed) { finishResult("case_failed"); return }
        if (mode in setOf("playlist", "layoutswitch")) index = cases.lastIndex
        output?.closePhase = "explicit_stop"
        playback!!.player.stop()
        waitForClose(System.nanoTime() + 3_000_000_000L)
    }
    private fun waitForClose(deadline: Long) {
        if (terminal) return
        val target = output
        if (target == null || target.opens == target.closes) {
            index++
            if (index == cases.size) finishResult("completed") else playCase()
        } else if (System.nanoTime() >= deadline) finishResult("output_retirement_timeout")
        else main.postDelayed({ waitForClose(deadline) }, 20)
    }
    private fun finishResult(reason: String) {
        if (terminal) return
        terminal = true; main.removeCallbacks(timeout)
        main.removeCallbacks(progress)
        var terminalReason = reason
        output?.closePhase = "release"
        try { playback?.release() } catch (error: Exception) {
            terminalReason = "release_failed:${error.javaClass.simpleName}"
            results.put(JSONObject().put("event", "release_error").put("type", error.javaClass.name).put("message", error.message?.take(512) ?: JSONObject.NULL))
            Log.e(TAG, "release_failed", error)
        }
        playback = null
        awaitSourceClose(terminalReason, android.os.SystemClock.elapsedRealtime() + 3000)
    }
    private fun awaitSourceClose(reason: String, deadlineMs: Long) {
        val snapshot = sourceCloseProbe?.snapshot()
        if (snapshot != null && snapshot.pending > 0 && android.os.SystemClock.elapsedRealtime() < deadlineMs) {
            main.postDelayed({ awaitSourceClose(reason, deadlineMs) }, 20)
            return
        }
        finishRetirementResult(reason, snapshot)
    }
    private fun finishRetirementResult(reason: String, source: DebugSourceCloseProbe.Snapshot?) {
        var terminalReason = reason
        val target = output
        for (i in 0 until transitionEvents.length()) results.put(transitionEvents.getJSONObject(i).put("event", "transition"))
        target?.closeEvents()?.forEach { results.put(it) }
        if (target != null && target.opens != target.closes) terminalReason = "output_retirement_unresolved"
        val outputClosed = target == null || target.opens == target.closes
        val sourceClosed = source != null && source.registered > 0 && source.closed == source.registered && source.failed == 0 && source.noSession == 0 && source.pending == 0
        var inputDeleted = false
        if (seekFile != null && sourceClosed && outputClosed) inputDeleted = seekFile!!.delete()
        if (seekFile != null && terminalReason == "completed" && (!sourceClosed || !inputDeleted)) terminalReason = "source_retirement_unresolved"
        val factory = audit?.snapshot()
        if (factory != null && (!factory.compositionVerified || factory.forbiddenAttempts != 0)) terminalReason = "factory_audit_failed"
        val status = when (terminalReason) {
            "completed" -> if (mode == "wrong") "wrong_reference_detected" else if (mode == "dtsdelayed") "prefix_limitation_observed" else "passed_software"
            "legacy_refused_before_open", "invalid_tag_refused_before_output", "untagged_native_unqualified_before_output", "cancelled_after_open", "dts_carrier_refused_before_output", "dts_indeterminate_before_output", "stereo_carrier_diagnosed_before_typed_output", "changed_owner_refused_before_reopen", "changed_owner_refused_before_output", "wrong_wire_map_refused_before_write" -> "passed_negative"
            "output_retirement_unresolved", "source_retirement_unresolved" -> "unresolved"
            else -> "failed"
        }
        for (i in 0 until results.length()) Log.i(TAG, JSONObject().put("run_id", runId).put("event", "case").put("case_index", i).put("result", results.getJSONObject(i)).toString())
        if (::cases.isInitialized) cases.forEachIndexed { i, item ->
            Log.i(TAG, JSONObject().put("run_id", runId).put("event", "input").put("case_index", i)
                .put("name", item.name).put("wave_mask", item.mask).put("android_mask", if (item.mask == 3) 0x0c else androidMask(item.mask))
                .put("channels", item.channels).put("frames", item.frameCount).put("sha256", sha(item.bytes)).toString())
        }
        Log.i(TAG, JSONObject().put("run_id", runId).put("event", "terminal").put("mode", modeOrUnknown()).put("reason", terminalReason)
            .put("case_count", results.length()).put("input_count", if (::cases.isInitialized) cases.size else 0)
            .put("status", status).put("opens", target?.opens ?: 0).put("closes", target?.closes ?: 0).put("legacy_opens", target?.legacyOpens ?: 0)
            .put("source_retirement", if (seekFile == null) "not_reported" else if (sourceClosed) "host_closed" else "unresolved")
            .put("source_close_registered", source?.registered ?: JSONObject.NULL).put("source_close_success", source?.closed ?: JSONObject.NULL)
            .put("source_close_failed", source?.failed ?: JSONObject.NULL).put("source_close_no_session", source?.noSession ?: JSONObject.NULL)
            .put("source_close_pending", source?.pending ?: JSONObject.NULL).put("private_input_deleted", if (seekFile != null) inputDeleted else JSONObject.NULL)
            .put("output_closed", outputClosed)
            .put("source_creations", sourceCreations.get())
            .put("dts_input_sha256", if (modeOrUnknown().startsWith("dtsgenuine")) intent.getStringExtra("dts_sha") ?: JSONObject.NULL else JSONObject.NULL)
            .put("dts_packing", if (modeOrUnknown().startsWith("dts")) intent.getStringExtra("packing") ?: "BE16" else JSONObject.NULL)
            .put("factory_audit", factory?.let { JSONObject().put("verified", it.compositionVerified).put("forbidden_attempts", it.forbiddenAttempts).put("coverage", it.nativeCoverage) } ?: JSONObject.NULL).toString())
        finish()
    }
    private fun modeOrUnknown() = if (::mode.isInitialized) mode else "unknown"
    private fun expectedDtsDetail(): String? {
        val packing = intent.getStringExtra("packing") ?: "BE16"
        if (packing !in setOf("BE16", "LE16", "BE14", "LE14")) return null
        val genuine = mode.startsWith("dtsgenuine")
        val first = if (genuine) intent.getIntExtra("first_offset", -1) else intent.getIntExtra("offset", 0)
        val firstLength = if (genuine) intent.getIntExtra("first_length", -1) else if (packing.endsWith("14")) 128 else 112
        val second = if (genuine) intent.getIntExtra("second_offset", -1) else first + firstLength
        val secondLength = if (genuine) intent.getIntExtra("second_length", -1) else firstLength
        if (first < 0 || firstLength <= 0 || second != first + firstLength || secondLength <= 0) return null
        return "first=$first:$firstLength second=$second:$secondLength packing=$packing"
    }
    private val progress = object : Runnable {
        override fun run() {
            if (terminal) return
            playback?.let { handle ->
                maxPositionMs = maxOf(maxPositionMs, handle.player.currentPosition)
                if (handle.signalPath.value.decoderName?.startsWith("FFmpeg 9.1") == true) sawNativeDecoder = true
                if (mode == "rebind" && !rebindRequested && output?.activeOutput != null && (output?.frames ?: 0) > 0 && handle.player.isPlaying) {
                    val buffered = handle.player.bufferedPosition
                    if (buffered < rebindTargetMs) {
                        rebindFramesBefore = output?.frames ?: 0; rebindBufferedMs = buffered
                        rebindRequested = true; handle.player.seekTo(rebindTargetMs)
                    }
                }
                if (mode == "pause" && !pauseStarted && output?.activeOutput != null && handle.player.isPlaying) {
                    pauseStarted = true; handle.player.pause()
                    awaitPaused(handle, System.nanoTime() + 2_000_000_000L)
                }
            }
            main.postDelayed(this, 2)
        }
    }
    private fun awaitPaused(handle: UsbDacPlayback, deadline: Long) {
        if (terminal) return
        if (!handle.player.isPlaying && output?.outputPlaying == false) {
            pauseAcknowledged = true
            val beforeOutput = output?.activeOutput
            val beforePosition = handle.player.currentPosition; val beforePlayed = beforeOutput?.playedFrames
            pauseBeforePosition = beforePosition; pauseBeforeFrames = beforePlayed
            main.postDelayed({
                if (!terminal) {
                    val afterPlayed = output?.activeOutput?.playedFrames
                    val afterPosition = handle.player.currentPosition
                    pauseSameOutput = beforeOutput != null && beforeOutput === output?.activeOutput
                    pauseAfterFrames = afterPlayed; pauseAfterPosition = afterPosition
                    pauseValid = beforePlayed != null && afterPlayed == beforePlayed && afterPosition - beforePosition in 0L..1L
                    handle.player.play()
                }
            }, 150)
        } else if (System.nanoTime() >= deadline) finishResult("pause_ack_timeout")
        else main.postDelayed({ awaitPaused(handle, deadline) }, 5)
    }
    override fun onDestroy() { if (!terminal) finishResult("destroyed"); super.onDestroy() }

    private class MemoryOutput(private val current: () -> Case, private val mode: String) : LayoutAwareOutputSource {
        @Volatile var opens = 0; @Volatile var closes = 0; @Volatile var legacyOpens = 0
        @Volatile var frames = 0L; @Volatile var mismatch = 0L
        @Volatile var activeOutput: PcmOutput? = null
        @Volatile var outputPlaying = true
        // A close before our teardown request can still be Media3 error teardown; do not call it natural.
        @Volatile var closePhase = "before_probe_teardown"
        private val closeRecords = mutableListOf<JSONObject>()
        fun closeEvents(): List<JSONObject> = synchronized(closeRecords) { closeRecords.toList() }
        @Volatile private var wrong = false
        @Volatile private var startFrame = 0; @Volatile private var repetitions = 1
        @Volatile private var pendingSeek: Int? = null
        @Volatile var seekResetObserved = false
        fun requestSeek(firstFrame: Int) { pendingSeek = firstFrame }
        @Synchronized private fun applySeekReset() {
            pendingSeek?.let { startFrame = it; frames = 0; mismatch = 0; seekResetObserved = true; pendingSeek = null }
        }
        fun begin(case: Case, wrongReference: Boolean, firstFrame: Int, repeats: Int) {
            check(opens == closes); closePhase = "before_probe_teardown"; frames = 0; mismatch = 0; wrong = wrongReference; startFrame = firstFrame; repetitions = repeats; pendingSeek = null; seekResetObserved = false; check(case.channels in setOf(2, 6, 8))
        }
        override fun formatSupport(request: StreamRequest) = if (request.channels <= 2)
            OutputSupport(OutputFormatSupport.UNSUPPORTED, request, reason = "typed goal output is multichannel only") else OutputSupport(OutputFormatSupport.UNKNOWN, request)
        override fun layoutSupport(request: PcmLayoutRequest) = if (request.request.encoding == StreamEncoding.PCM && request.request.bitDepth == 32) PcmLayoutSupport.EXACT_PENDING_NEGOTIATION else PcmLayoutSupport.UNSUPPORTED
        override fun openLayout(request: PcmLayoutRequest): LayoutOpenedOutput {
            if (pendingSeek != null) applySeekReset()
            val item = current(); check(request.request.channels == item.channels && request.request.sampleRate == 48000 && request.request.bitDepth == 32)
            val sourcePositions = checkNotNull(PcmLayouts.fromAndroidMask(checkNotNull(PcmLayouts.androidMask(request.layout)), PcmLayoutEvidence.WAVE_HEADER)).orderedChannels.map { it.position }
            val order = request.layout.orderedChannels.indices.reversed().toList()
            val wire = if (mode == "wrongmap") PcmLayouts.side51.mapIndexed { lane, position -> CaptureChannel(lane, position) }
                else order.mapIndexed { lane, producer -> request.layout.orderedChannels[producer].copy(index = lane) }
            val wireSource = if (mode == "wrongmap") wire.indices.toList() else wire.map { sourcePositions.indexOf(it.position).also { source -> check(source >= 0) } }
            opens++; val outputId = opens; val openedAt = android.os.SystemClock.elapsedRealtimeNanos()
            var first = true; var playing = true; var ended = false; var closed = false; var written = 0L; var presented = 0L; var tick = openedAt
            val pcm = object : PcmOutput {
                private fun advance() {
                    val now = android.os.SystemClock.elapsedRealtimeNanos()
                    if (mode in setOf("pause", "rebind") && playing) {
                        val elapsed = (now - tick).coerceAtLeast(0) * 48000 / 1_000_000_000L
                        val advance = minOf(elapsed, written - presented); presented += advance
                        tick = if (advance == elapsed) tick + advance * 1_000_000_000L / 48000 else now
                    } else tick = now
                }
                @get:Synchronized override val writableBytes: Int get() {
                    advance()
                    return if (mode == "cancel") 0 else minOf(7L, (4800L - (written - presented)).coerceAtLeast(0),
                        ((item.frameCount - startFrame).toLong() * repetitions - frames).coerceAtLeast(0)).toInt() * item.channels * 4
                }
                @Synchronized override fun write(buffer: ByteBuffer): Int {
                    advance()
                    if (first) { first = false; return 0 }
                    val count = minOf(buffer.remaining() / (item.channels * 4), 7)
                    repeat(count) {
                        val frame = startFrame + (frames % (item.frameCount - startFrame)).toInt()
                        for (lane in wireSource) {
                            var expected = if (frame >= item.frameCount) { mismatch += 4; 0 }
                                else if (item.rawOracle) ByteBuffer.wrap(item.bytes, 68 + (frame * item.channels + lane) * 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
                                else if (item.flac) MultichannelFlacGoalInput.sample(frame, lane) else waveSample(frame, lane, item.frameCount)
                            if (wrong && frame == 0 && lane == 0) expected = expected xor 1
                            repeat(4) { byte -> if ((buffer.get().toInt() and 255) != ((expected ushr (byte * 8)) and 255)) mismatch++ }
                        }
                        frames++
                    }
                    written += count; if (playing && mode !in setOf("pause", "rebind")) presented = written
                    return count * item.channels * 4
                }
                @Synchronized override fun play() { advance(); playing = true; outputPlaying = true; if (mode !in setOf("pause", "rebind")) presented = written }
                @Synchronized override fun pause() { advance(); playing = false; outputPlaying = false }
                @Synchronized override fun flush() { written = 0; presented = 0; ended = false; tick = android.os.SystemClock.elapsedRealtimeNanos(); if (pendingSeek != null) applySeekReset() }
                @Synchronized override fun drain() { ended = true }
                @get:Synchronized override val isDrained: Boolean get() { advance(); return ended && presented == written }
                @get:Synchronized override val playedFrames: Long get() { advance(); return presented }
                @get:Synchronized override val latencyFrames: Long get() { advance(); return written - presented }
                override val bitPerfect = MutableStateFlow<BitPerfectState>(BitPerfectState.Unverifiable("in-memory mapped PCM"))
                @Synchronized override fun close() { if (!closed) {
                    advance(); closed = true; activeOutput = null
                    val failed = mode == "closefail"
                    synchronized(closeRecords) { if (closeRecords.size < 64) closeRecords.add(JSONObject()
                        .put("event", "output_close").put("output_id", outputId).put("phase", closePhase)
                        .put("opened_elapsed_ns", openedAt).put("closed_elapsed_ns", android.os.SystemClock.elapsedRealtimeNanos())
                        .put("accepted_frames", written).put("presented_frames", presented).put("total_accepted_frames", frames)
                        .put("failed", failed)) }
                    if (failed) throw java.io.IOException("injected mapped close failure")
                    closes++
                } }
            }
            activeOutput = pcm
            val r = request.request
            return LayoutOpenedOutput(OpenedOutput(pcm, WriteFormat(r.sampleRate, r.channels, 4, 32, r.sampleRate, r.encoding), r),
                PcmLayoutDescriptor(wire, PcmLayoutEvidence.SUPPLIED_OUTPUT, request.layout.descriptorRevision), order)
        }
        override fun open(request: StreamRequest): OpenedOutput { legacyOpens++; throw IllegalStateException("legacy open") }
        override fun close(output: OpenedOutput) = output.output.close()
        override fun takeLookAgain() = false
        override fun setVolumeMultiplier(multiplier: Float) = Unit
    }
    companion object {
        private const val TAG = "MultichannelPcmGoal"
        private const val ACTION = "dev.usbdac.validator.RUN_MULTICHANNEL_PCM_GOAL"
        private fun androidMask(mask: Int) = when (mask) { 3 -> 0x0c; 0x003f -> 0x00fc; 0x060f -> 0x183c; 0x063f -> 0x18fc; else -> error("mask") }
        private fun sourcePositions(mask: Int) = checkNotNull(PcmLayouts.fromAndroidMask(androidMask(mask), PcmLayoutEvidence.WAVE_HEADER)).orderedChannels.map { it.position }
        private fun waveSample(frame: Int, lane: Int, total: Int): Int = when {
            frame == lane -> listOf(Int.MIN_VALUE, Int.MAX_VALUE, 1, -1, 16777217, 16777218, 0x30000006, 0x30000007)[lane]
            frame == total - 1 - lane -> -0x40000000 + lane * 65537
            else -> (frame * 104729 + lane * 1000003) xor (lane shl 24)
        }
        private fun makeCase(mask: Int, flac: Boolean): Case {
            val channels = if (mask == 0x063f) 8 else 6
            val bytes = if (flac) MultichannelFlacGoalInput.tagged(mask) else wave(channels, mask, MultichannelFlacGoalInput.FRAME_COUNT)
            return Case("${mask.toString(16)}.${if (flac) "flac" else "wav"}", mask, channels, flac, bytes)
        }
        private fun wave(channels: Int, mask: Int, frameCount: Int): ByteArray {
            val dataSize = frameCount * channels * 4
            val payload = ByteBuffer.allocate(dataSize).order(ByteOrder.LITTLE_ENDIAN).apply {
                repeat(frameCount) { frame -> repeat(channels) { lane -> putInt(waveSample(frame, lane, frameCount)) } }
            }.array()
            return wavePayload(channels, mask, payload)
        }
        private fun wavePayload(channels: Int, mask: Int, data: ByteArray): ByteArray {
            val dataSize = ((data.size + channels * 4 - 1) / (channels * 4)) * channels * 4
            return ByteBuffer.allocate(68 + dataSize).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray()); putInt(capacity() - 8); put("WAVEfmt ".toByteArray()); putInt(40)
                putShort(0xfffe.toShort()); putShort(channels.toShort()); putInt(48000); putInt(48000 * channels * 4)
                putShort((channels * 4).toShort()); putShort(32); putShort(22); putShort(32); putInt(mask)
                put(byteArrayOf(1, 0, 0, 0, 0, 0, 0x10, 0, 0x80.toByte(), 0, 0, 0xaa.toByte(), 0, 0x38, 0x9b.toByte(), 0x71))
                put("data".toByteArray()); putInt(dataSize); put(data)
            }.array()
        }
        /** Syntactic DTS core framing only; this is not a decodable-DTS claim. */
        private fun dtsPayload(packing: String, offset: Int, truncated: Boolean, invalid: Boolean = false): ByteArray {
            require(packing in setOf("BE16", "LE16", "BE14", "LE14") && offset in setOf(0, 2))
            val frame = ByteArray(112); var bit = 0
            fun put(value: Long, count: Int) { for (i in count - 1 downTo 0) { if (value and (1L shl i) != 0L) frame[bit / 8] = (frame[bit / 8].toInt() or (1 shl (7 - bit % 8))).toByte(); bit++ } }
            put(0x7ffe8001, 32); put(1, 1); put(31, 5); put(0, 1); put(15, 7); put(111, 14); put(9, 6); put(8, 4); put(29, 5)
            put(if (invalid) 1L else 0L, 1); put(0, 4); put(0, 3); put(0, 1); put(0, 1); put(0, 2); put(0, 1); put(0, 1); put(0, 4); put(0, 2); put(0, 3)
            val packed = if (packing.endsWith("14")) ByteArray(128).also { out ->
                for (word in 0 until 64) {
                    var value = 0
                    for (j in 0 until 14) { val n = word * 14 + j; value = (value shl 1) or ((frame[n / 8].toInt() ushr (7 - n % 8)) and 1) }
                    if (word == 1) value = value or 0xc000
                    out[word * 2] = (value ushr 8).toByte(); out[word * 2 + 1] = value.toByte()
                }
            } else frame.copyOf()
            if (packing.startsWith("LE")) for (i in packed.indices step 2) { val x = packed[i]; packed[i] = packed[i + 1]; packed[i + 1] = x }
            return ByteArray(offset) + packed + if (truncated) packed.copyOf(12) else packed
        }
        private fun stereoWave(payload: ByteArray, extensible: Boolean): ByteArray {
            val size = (payload.size + 3) / 4 * 4
            return ByteBuffer.allocate((if (extensible) 68 else 44) + size).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray()); putInt(capacity() - 8); put("WAVEfmt ".toByteArray()); putInt(if (extensible) 40 else 16)
                putShort(if (extensible) 0xfffe.toShort() else 1.toShort()); putShort(2); putInt(48000); putInt(192000); putShort(4); putShort(16)
                if (extensible) { putShort(22); putShort(16); putInt(3); put(byteArrayOf(1, 0, 0, 0, 0, 0, 0x10, 0, 0x80.toByte(), 0, 0, 0xaa.toByte(), 0, 0x38, 0x9b.toByte(), 0x71)) }
                put("data".toByteArray()); putInt(size); put(payload)
            }.array()
        }
        private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
    }
}
