package dev.usbdac

import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.usbdac.formats.essential.EssentialFormats
import dev.usbdac.player.DebugSelectorBridge
import dev.usbdac.player.UsbDacPlayback
import dev.usbdac.player.UsbDacPlayer
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Private staged references; this is a no-DAC Android and strict SDK selection goal. */
@UnstableApi
@RunWith(AndroidJUnit4::class)
class AacLcGoalTest {
    @Test fun android_1_adts_full() = positive(1, "adts", false, "full")
    @Test fun android_1_adts_interior() = positive(1, "adts", false, "interior")
    @Test fun android_1_adts_nearEnd() = positive(1, "adts", false, "nearEnd")
    @Test fun selected_1_adts_full() = positive(1, "adts", true, "full")
    @Test fun selected_1_adts_interior() = positive(1, "adts", true, "interior")
    @Test fun selected_1_adts_nearEnd() = positive(1, "adts", true, "nearEnd")
    @Test fun android_1_mp4_full() = positive(1, "mp4", false, "full")
    @Test fun android_1_mp4_interior() = positive(1, "mp4", false, "interior")
    @Test fun android_1_mp4_nearEnd() = positive(1, "mp4", false, "nearEnd")
    @Test fun selected_1_mp4_full() = positive(1, "mp4", true, "full")
    @Test fun selected_1_mp4_interior() = positive(1, "mp4", true, "interior")
    @Test fun selected_1_mp4_nearEnd() = positive(1, "mp4", true, "nearEnd")
    @Test fun android_2_adts_full() = positive(2, "adts", false, "full")
    @Test fun android_2_adts_interior() = positive(2, "adts", false, "interior")
    @Test fun android_2_adts_nearEnd() = positive(2, "adts", false, "nearEnd")
    @Test fun selected_2_adts_full() = positive(2, "adts", true, "full")
    @Test fun selected_2_adts_interior() = positive(2, "adts", true, "interior")
    @Test fun selected_2_adts_nearEnd() = positive(2, "adts", true, "nearEnd")
    @Test fun android_2_mp4_full() = positive(2, "mp4", false, "full")
    @Test fun android_2_mp4_interior() = positive(2, "mp4", false, "interior")
    @Test fun android_2_mp4_nearEnd() = positive(2, "mp4", false, "nearEnd")
    @Test fun selected_2_mp4_full() = positive(2, "mp4", true, "full")
    @Test fun selected_2_mp4_interior() = positive(2, "mp4", true, "interior")
    @Test fun selected_2_mp4_nearEnd() = positive(2, "mp4", true, "nearEnd")
    @Test fun negative_malformed() = negativeCase("malformed")
    @Test fun negative_drm() = negativeCase("drm")
    @Test fun negative_encrypted() = negativeCase("encrypted")
    @Test fun negative_unsupported() = negativeCase("unsupported")

    private fun withActivity(block: (SelectedUsbFocusActivity, File, org.json.JSONArray) -> Unit) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val activity = instrumentation.startActivitySync(Intent(instrumentation.context, SelectedUsbFocusActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as SelectedUsbFocusActivity
        try {
            val deadline = SystemClock.elapsedRealtime() + 10_000
            while (!(activity.resumed && activity.focused) && SystemClock.elapsedRealtime() < deadline) Thread.sleep(25)
            assertTrue("foreground focus", activity.resumed && activity.focused)
            val root = File(activity.cacheDir, "aac-lc-goal").canonicalFile
            val cases = JSONObject(File(root, "manifest.json").readText()).getJSONArray("cases")
            assertEquals(4, cases.length())
            block(activity, root, cases)
        } finally { instrumentation.runOnMainSync { activity.finish() } }
    }
    private fun positive(channels: Int, container: String, selected: Boolean, phase: String) = withActivity { activity, root, cases ->
        val c = (0 until cases.length()).map { cases.getJSONObject(it) }.single { it.getInt("channels") == channels && it.getString("container") == container }
        val input = child(root, c.getString("input")); val reference = child(root, c.getString("reference"))
        assertEquals(c.getString("input_sha256"), hash(input)); assertEquals(c.getString("reference_sha256"), hash(reference))
        val expected = reference.readBytes(); val frames = c.getInt("frames")
        assertEquals(frames * channels * 2, expected.size)
        val seek = when (phase) { "full" -> 0L; "interior" -> 500L; "nearEnd" -> frames * 1000L / 48000 - 100; else -> error("phase") }
        runCase(activity, input, expected, channels, seek, selected)
        assertEquals(c.getString("input_sha256"), hash(input)); assertEquals(c.getString("reference_sha256"), hash(reference))
    }
    private fun negativeCase(kind: String) = withActivity { activity, root, cases ->
        val stereo = (0 until cases.length()).map { cases.getJSONObject(it) }.single { it.getInt("channels") == 2 && it.getString("container") == "mp4" }
        val original = child(root, stereo.getString("input"))
        assertEquals(stereo.getString("input_sha256"), hash(original))
        var transient: File? = null
        try {
            val item = when (kind) {
                "malformed" -> MediaItem.fromUri(Uri.fromFile(File.createTempFile("aac-malformed-", ".m4a", root).also { transient = it; it.writeBytes(original.readBytes().copyOf(12)) }))
                "encrypted" -> MediaItem.fromUri(Uri.fromFile(File.createTempFile("aac-encrypted-", ".m4a", root).also { transient = it; it.writeBytes(encryptedSampleEntry(original.readBytes())) }))
                "drm" -> MediaItem.Builder().setUri(Uri.fromFile(original)).setDrmConfiguration(
                    MediaItem.DrmConfiguration.Builder(C.WIDEVINE_UUID).setLicenseUri("https://invalid.invalid/aac-goal").build()).build()
                "unsupported" -> MediaItem.fromUri(Uri.fromFile(original))
                else -> error("negative kind")
            }
            negative(activity, item, if (kind == "unsupported") 1 else 2, kind)
        } finally { transient?.delete() }
    }

    private fun runCase(activity: SelectedUsbFocusActivity, file: File, reference: ByteArray, channels: Int, seekMs: Long, selected: Boolean) {
        val instrumentation = InstrumentationRegistry.getInstrumentation(); val done = CountDownLatch(1)
        val platform = if (selected) SelectedUsbPcmGoalTest.GoalPlatform(channels, 16, aacThroughput = true) else null
        var playback: UsbDacPlayback? = null; var error: PlaybackException? = null; var ended = false
        var decoder: String? = null; var trackEncoding: Int? = null; var trackRate: Int? = null; var duration = -1L
        var sourceDecision: String? = null; var route: String? = null; var outputEncoding: Int? = null
        try {
            instrumentation.runOnMainSync {
                val builder = UsbDacPlayer.Builder(activity).setPlaybackExtension(EssentialFormats())
                if (platform != null) builder.setSdkOutputPolicy(OutputPolicy(force = OutputKind.DIRECT_USB, allowConversion = false, allowWidening = false, dacConfig = DacConfig(requireHardwareVolume = false)))
                val handle = if (platform != null) DebugSelectorBridge.install(builder) { _, policy -> OutputSelector(platform, policy) }.build() else builder.build()
                playback = handle
                handle.player.addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(state: Int) { if (state == Player.STATE_ENDED) { ended = true; duration = handle.player.duration; done.countDown() } }
                    override fun onPlayerError(e: PlaybackException) { error = e; done.countDown() }
                })
                handle.player.setMediaItem(MediaItem.fromUri(Uri.fromFile(file)), seekMs)
                handle.player.prepare(); handle.player.play()
            }
            val finished = done.await(30, TimeUnit.SECONDS)
            if (!finished) instrumentation.runOnMainSync {
                val player = checkNotNull(playback).player
                Log.e("AacLcGoal", "timeout file=${file.name} selected=$selected seek_ms=$seekMs state=${player.playbackState} playing=${player.isPlaying} play_when_ready=${player.playWhenReady} suppression=${player.playbackSuppressionReason} position_ms=${player.currentPosition} buffered_ms=${player.bufferedPosition} duration_ms=${player.duration} resumed=${activity.resumed} focus=${activity.focused} opens=${platform?.link?.opens} accepted_frames=${platform?.link?.output?.playedFrames} drains=${platform?.link?.output?.drainCalls} closes=${platform?.link?.closes}")
            }
            assertTrue("AAC playback timeout: ${file.name} seek=$seekMs selected=$selected", finished)
            error?.let { throw AssertionError("AAC playback failed", it) }
            assertTrue(ended)
            instrumentation.runOnMainSync {
                val signal = checkNotNull(playback).signalPath.value
                decoder = signal.decoderName; trackEncoding = signal.audioTrackEncoding; trackRate = signal.audioTrackSampleRate
                sourceDecision = signal.lastSourceDecision?.reason; route = signal.observedRoute; outputEncoding = signal.outputPcmEncoding
            }
        } finally {
            instrumentation.runOnMainSync { playback?.release() }
            platform?.let { Log.i("AacLcGoal", "retired file=${file.name} seek_ms=$seekMs opens=${it.link.opens} accepted_frames=${it.link.output.playedFrames} drains=${it.link.output.drainCalls} output_closes=${it.link.output.closeCalls} link_closes=${it.link.closes}") }
        }
        assertTrue("AAC must use an initialized Android MediaCodec: $decoder", decoder?.startsWith("MediaCodec:") == true)
        if (platform == null) {
            assertNotNull("actual AudioTrack encoding", trackEncoding)
            assertEquals(48000, trackRate)
            Log.i("AacLcGoal", "file=${file.name} channels=$channels seek_ms=$seekMs duration_ms=$duration decoder=$decoder audio_track_encoding=$trackEncoding audio_track_rate=$trackRate route=$route source=$sourceDecision output=android")
        } else {
            assertEquals(1, platform.link.opens); assertEquals(1, platform.link.closes)
            assertTrue("initial zero write was exercised", platform.link.output.zeroWriteVerified)
            assertTrue("initial partial write was exercised", platform.link.output.partialWriteVerified)
            val actual = platform.link.output.bytes.toByteArray()
            val start = (seekMs * 48).toInt() * channels * 2
            assertTrue(start <= reference.size)
            val suffix = reference.copyOfRange(start, reference.size)
            Log.i("AacLcGoal", "comparison file=${file.name} channels=$channels seek_ms=$seekMs requested_frame=${seekMs * 48} requested_au=${seekMs * 48 / 1024} requested_au_offset=${seekMs * 48 % 1024} expected_frames=${suffix.size / (channels * 2)} actual_frames=${actual.size / (channels * 2)} missing_frames=${(suffix.size - actual.size) / (channels * 2)} output_bytes=${actual.size} drains=${platform.link.output.drainCalls} output_closes=${platform.link.output.closeCalls} link_opens=${platform.link.opens} link_closes=${platform.link.closes}")
            assertEquals("exact decoded frame count", suffix.size, actual.size)
            var max = 0; var squares = 0.0
            for (i in actual.indices step 2) {
                val a = ((actual[i].toInt() and 255) or (actual[i + 1].toInt() shl 8)).toShort().toInt()
                val b = ((suffix[i].toInt() and 255) or (suffix[i + 1].toInt() shl 8)).toShort().toInt()
                val d = kotlin.math.abs(a - b); max = maxOf(max, d); squares += d.toDouble() * d
            }
            val rms = kotlin.math.sqrt(squares / (actual.size / 2).coerceAtLeast(1))
            Log.i("AacLcGoal", "file=${file.name} channels=$channels seek_ms=$seekMs frames=${actual.size / (channels * 2)} max_lsb=$max rms_lsb=$rms duration_ms=$duration decoder=$decoder pcm_encoding=$outputEncoding route=$route source=$sourceDecision output=software-selected")
            assertTrue("maximum error $max", max <= 8); assertTrue("RMS error $rms", rms <= 2.0)
        }
    }
    private fun child(root: File, name: String): File = File(root, name).canonicalFile.also { require(it.parentFile == root && it.isFile) }
    private fun hash(file: File): String = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun negative(activity: SelectedUsbFocusActivity, item: MediaItem, advertisedChannels: Int, kind: String) {
        val instrumentation = InstrumentationRegistry.getInstrumentation(); val done = CountDownLatch(1)
        val platform = SelectedUsbPcmGoalTest.GoalPlatform(advertisedChannels, 16, aacThroughput = true)
        var handle: UsbDacPlayback? = null; var error: PlaybackException? = null; var synchronous: IllegalArgumentException? = null
        try {
            instrumentation.runOnMainSync {
                val builder = UsbDacPlayer.Builder(activity).setPlaybackExtension(EssentialFormats())
                    .setSdkOutputPolicy(OutputPolicy(force = OutputKind.DIRECT_USB, allowConversion = false, allowWidening = false, dacConfig = DacConfig(requireHardwareVolume = false)))
                val player = DebugSelectorBridge.install(builder) { _, policy -> OutputSelector(platform, policy) }.build(); handle = player
                player.player.addListener(object : Player.Listener {
                    override fun onPlayerError(e: PlaybackException) { error = e; done.countDown() }
                    override fun onPlaybackStateChanged(state: Int) { if (state == Player.STATE_ENDED) done.countDown() }
                })
                try { player.player.setMediaItem(item); player.player.prepare(); player.player.play() }
                catch (failure: IllegalArgumentException) {
                    if (kind != "drm") throw failure
                    synchronous = failure; done.countDown()
                }
            }
            assertTrue("$kind timeout", done.await(30, TimeUnit.SECONDS))
            if (kind == "drm") {
                assertEquals("Protected MediaItems are not supported", synchronous?.message)
                assertNull(error)
            } else {
            val actual = checkNotNull(error) { "$kind must produce a typed player error" }
            val chain = generateSequence(actual as Throwable?) { it.cause }.take(16).mapNotNull { it.message }.joinToString(" | ")
            if (kind == "encrypted") assertTrue("encrypted sample entry must be recognized: $chain", chain.contains("protect", true) || chain.contains("encrypt", true) || chain.contains("enca", true))
            Log.i("AacLcGoal", "negative=$kind error=${actual.errorCodeName} chain=${chain.take(600)} opens=${platform.link.opens} bytes=${platform.link.output.bytes.size()}")
            }
        } finally { instrumentation.runOnMainSync { handle?.release() } }
        assertEquals("$kind must not open selected output", 0, platform.link.opens)
        assertEquals(0, platform.link.output.bytes.size())
    }
    private fun encryptedSampleEntry(bytes: ByteArray): ByteArray {
        val out = bytes.copyOf()
        fun read32(at: Int): Long = ((out[at].toLong() and 255) shl 24) or ((out[at + 1].toLong() and 255) shl 16) or ((out[at + 2].toLong() and 255) shl 8) or (out[at + 3].toLong() and 255)
        fun walk(start: Int, end: Int, depth: Int): Boolean {
            require(depth <= 8); var at = start
            while (at < end) {
                require(end - at >= 8); val size = read32(at); require(size >= 8 && size <= end - at)
                val next = at + size.toInt(); val type = String(out, at + 4, 4, Charsets.ISO_8859_1)
                if (type == "stsd") {
                    require(size >= 24 && read32(at + 12) > 0 && String(out, at + 20, 4, Charsets.ISO_8859_1) == "mp4a")
                    "enca".toByteArray().copyInto(out, at + 20); return true
                }
                if (type in setOf("moov", "trak", "mdia", "minf", "stbl") && walk(at + 8, next, depth + 1)) return true
                at = next
            }
            return false
        }
        check(walk(0, out.size, 0)); return out
    }
}
