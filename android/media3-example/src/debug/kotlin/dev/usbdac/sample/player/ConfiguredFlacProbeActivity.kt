package dev.usbdac.sample.player

import android.app.Activity
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import dev.usbdac.BitPerfectState
import dev.usbdac.PcmOutput
import dev.usbdac.StreamRequest
import dev.usbdac.WriteFormat
import dev.usbdac.formats.essential.EssentialFormats
import dev.usbdac.media3.OpenedOutput
import dev.usbdac.media3.OutputSource
import dev.usbdac.player.UsbDacPlayback
import dev.usbdac.player.UsbDacPlayer
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Explicit debug probe: no-hint FLAC32 -> stock MP3 -> no-hint FLAC32. */
class ConfiguredFlacProbeActivity : Activity() {
    private data class Record(val request: StreamRequest, val bytes: ByteArrayOutputStream = ByteArrayOutputStream(), var closes: Int = 0)
    private data class Snapshot(val request: StreamRequest, val bytes: ByteArray)
    private var playback: UsbDacPlayback? = null
    private val records = mutableListOf<Record>()
    private val probeScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (intent.action == "dev.usbdac.media3.example.RUN_LONG_ALAC_OWNER_PROBE") {
            try { Log.i("ConfiguredFlacProbe", "ownerResult=${dev.usbdac.formats.essential.StableOwnerProbe.run(this, cacheDir)}") }
            catch (failure: Throwable) { Log.e("ConfiguredFlacProbe", "ownerResult=failed", failure) }
            finish(); return
        }
        val longAlac = intent.action == "dev.usbdac.media3.example.RUN_LONG_ALAC_PROBE"
        val suppliedDefault = longAlac && intent.getBooleanExtra("supplied_default", false)
        val longSeekMs = if (longAlac) intent.getLongExtra("seek_ms", -1L) else -1L
        if (longAlac && longSeekMs !in -1L..30000L) { Log.e("ConfiguredFlacProbe", "invalid long seek"); finish(); return }
        val noTable = intent.action == "dev.usbdac.media3.example.RUN_CONFIGURED_FLAC_NO_TABLE_SEEK_PROBE"
        val repeatCaf = intent.action == "dev.usbdac.media3.example.RUN_REPEATED_CAF_PROBE"
        val seekMode = noTable || intent.action == "dev.usbdac.media3.example.RUN_CONFIGURED_FLAC_SEEK_PROBE" || longSeekMs >= 0
        if (!longAlac && !seekMode && !repeatCaf && intent.action != "dev.usbdac.media3.example.RUN_CONFIGURED_FLAC_PROBE") { finish(); return }
        window.decorView.postDelayed({ if (!isFinishing) { Log.e("ConfiguredFlacProbe", "deadline expired"); finish() } }, if (longAlac) 90000 else 30000)
        val reference = assets.open(if (repeatCaf || longAlac) "expanded/ref24.pcm" else "flac32-reference.pcm").use { it.readBytes() }
        fun local(asset: String, name: String): MediaItem {
            val file = File(cacheDir, name)
            assets.open(asset).use { input -> file.outputStream().use { input.copyTo(it) } }
            return MediaItem.fromUri(android.net.Uri.fromFile(file))
        }
        val items = if (longAlac) {
            val directory = getExternalFilesDir(null)
            val file = directory?.let { File(it, "long-alac-input") }
            if (file == null || !file.isFile || file.length() <= 1024 * 1024 || file.length() > 64L * 1024 * 1024) {
                Log.e("ConfiguredFlacProbe", "long input missing or outside bounded size"); finish(); return
            }
            listOf(MediaItem.fromUri(android.net.Uri.fromFile(file)))
        }
            else if (seekMode) listOf(local(if (noTable) "flac32-no-seektable.flac" else "flac32.flac", "seek-no-hint"))
            else if (repeatCaf) listOf(local("expanded/alac24.caff", "caf-first-no-hint"), local("expanded/alac24.caff", "caf-second-no-hint"))
            else listOf(local("flac32.flac", "first-no-hint"), local("probe.mp3", "stock-no-hint"), local("flac32.flac", "last-no-hint"))
        val output = object : OutputSource {
            override fun open(request: StreamRequest): OpenedOutput {
                val record = Record(request); synchronized(records) { records.add(record) }
                val format = WriteFormat(request.sampleRate, request.channels, request.bitDepth / 8, request.bitDepth, request.sampleRate, request.encoding)
                val pcm = object : PcmOutput {
                    private var written = 0L; private var presented = 0L; private var playing = true
                    private var tick = SystemClock.elapsedRealtimeNanos()
                    private fun update() {
                        val now = SystemClock.elapsedRealtimeNanos()
                        if (playing) {
                            val possible = (now - tick) * format.counterRateHz / 1_000_000_000L
                            val n = minOf(possible, written - presented); presented += n
                            if (n == possible) tick += n * 1_000_000_000L / format.counterRateHz else tick = now
                        } else tick = now
                    }
                    override val writableBytes: Int get() { update(); return ((format.counterRateHz / 10 - (written - presented)).coerceAtLeast(0) * format.bytesPerFrame).toInt() }
                    override fun write(buffer: ByteBuffer): Int {
                        val size = minOf(buffer.remaining(), writableBytes, 4096) / format.bytesPerFrame * format.bytesPerFrame
                        val copy = ByteArray(size); buffer.get(copy); synchronized(records) { record.bytes.write(copy) }
                        written += size / format.bytesPerFrame; return size
                    }
                    override fun play() { update(); playing = true; tick = SystemClock.elapsedRealtimeNanos() }
                    override fun pause() { update(); playing = false }
                    override fun flush() { written = 0; presented = 0; synchronized(records) { if (seekMode) record.bytes.reset() }; tick = SystemClock.elapsedRealtimeNanos() }
                    override fun drain() = Unit
                    override val isDrained get() = run { update(); written == presented }
                    override val playedFrames get() = run { update(); presented }
                    override val latencyFrames get() = run { update(); written - presented }
                    override val bitPerfect = MutableStateFlow<BitPerfectState>(BitPerfectState.Unverifiable("memory probe"))
                    override fun close() { synchronized(records) { record.closes++ } }
                }
                Log.i("ConfiguredFlacProbe", "open=$request")
                return OpenedOutput(pcm, format, request)
            }
            override fun close(output: OpenedOutput) = output.output.close()
            override fun takeLookAgain() = false
            override fun setVolumeMultiplier(multiplier: Float) = Unit
        }
        val builder = UsbDacPlayer.Builder(this).setPlaybackExtension(EssentialFormats()).setPcmOutputSource(output)
        if (suppliedDefault) builder.setDataSourceFactory(androidx.media3.datasource.DefaultDataSource.Factory(this))
        val handle = builder.build()
        playback = handle
        val decoders = mutableListOf<String>()
        probeScope.launch {
            handle.signalPath.collect { report ->
                report.decoderName?.let { name ->
                    if (decoders.lastOrNull() != name) { decoders.add(name); Log.i("ConfiguredFlacProbe", "decoder=$name") }
                }
            }
        }
        handle.player.addListener(object : Player.Listener {
            var transitions = 0
            var sought = false
            var releasing = false
            var playerError: androidx.media3.common.PlaybackException? = null
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                transitions++
                Log.i("ConfiguredFlacProbe", "transition=$transitions index=${handle.player.currentMediaItemIndex} position=${handle.player.currentPosition}")
            }
            override fun onPlaybackStateChanged(state: Int) {
                Log.i("ConfiguredFlacProbe", "state=$state index=${handle.player.currentMediaItemIndex} position=${handle.player.currentPosition} report=${handle.signalPath.value}")
                if (state == Player.STATE_READY && seekMode && !sought) {
                    sought = true
                    handle.player.seekTo(if (longAlac) longSeekMs else 12)
                    handle.player.play()
                }
                if (state == Player.STATE_ENDED) {
                    // Release flushes the output. Freeze accepted EOS bytes before that lifecycle action.
                    val captured = synchronized(records) { records.map { Snapshot(it.request, it.bytes.toByteArray()) } }
                    window.decorView.post {
                        releasing = true
                        val releaseStarted = android.os.SystemClock.elapsedRealtime()
                        handle.release(); playback = null
                        val releaseMs = android.os.SystemClock.elapsedRealtime() - releaseStarted
                        releasing = false
                        val expectedLong = if (longAlac && !suppliedDefault) {
                            val startFrame = if (longSeekMs >= 0) Math.multiplyExact(longSeekMs, 48L) else 0L
                            val frames = 1_440_000L - startFrame
                            if (frames < 0 || frames > 1_440_000L) ByteArray(0) else ByteArray((frames * 8).toInt()) { i -> reference[((startFrame * 8 + i) % reference.size).toInt()] }
                        } else null
                        val endSeek = longAlac && longSeekMs == 30000L
                        val exact = if (longAlac && suppliedDefault) handle.signalPath.value.lastSourceDecision?.status == dev.usbdac.player.SourceDecisionStatus.UNQUALIFIED && decoders.none { it.startsWith("FFmpeg") }
                        else if (endSeek) captured.all { it.bytes.isEmpty() }
                        else if (longAlac) captured.size == 1 && captured[0].request.bitDepth == 32 && captured[0].bytes.contentEquals(expectedLong)
                        else if (repeatCaf) captured.size == 1 && captured[0].request.bitDepth == 32 && captured[0].bytes.contentEquals(reference + reference)
                        else if (seekMode) captured.size == 1 && captured[0].request.bitDepth == 32 &&
                            captured[0].bytes.contentEquals(reference.copyOfRange(576 * 8, reference.size))
                        else captured.size == 3 && captured.first().request.bitDepth == 32 && captured.last().request.bitDepth == 32 &&
                            captured.first().bytes.contentEquals(reference) && captured.last().bytes.contentEquals(reference)
                        fun describe(record: Snapshot, expected: ByteArray): String {
                            val actual = record.bytes
                            val mismatch = (0 until minOf(actual.size, expected.size)).firstOrNull { actual[it] != expected[it] }
                                ?: if (actual.size != expected.size) minOf(actual.size, expected.size) else -1
                            return "actual=${actual.size},expected=${expected.size},firstMismatch=$mismatch"
                        }
                        if (captured.isNotEmpty()) {
                            val firstExpected = if (longAlac) expectedLong ?: ByteArray(0) else if (repeatCaf) reference + reference else if (seekMode) reference.copyOfRange(576 * 8, reference.size) else reference
                            Log.i("ConfiguredFlacProbe", "firstNative=${describe(captured.first(), firstExpected)}")
                            if (!seekMode && !repeatCaf && captured.size >= 3) Log.i("ConfiguredFlacProbe", "lastNative=${describe(captured.last(), reference)}")
                        }
                        val middle = longAlac || seekMode || repeatCaf || (captured.size == 3 && captured[1].bytes.isNotEmpty())
                        val expectedTransitions = if (longAlac || seekMode) 1 else if (repeatCaf) 2 else 3
                        val backendEvidence = if (longAlac && suppliedDefault) decoders.none { it.startsWith("FFmpeg") } else if (endSeek) handle.signalPath.value.lastSourceDecision?.status == dev.usbdac.player.SourceDecisionStatus.NATIVE_CANDIDATE else if (longAlac || repeatCaf) decoders.any { it == "FFmpeg 9.1 ALAC" } && handle.signalPath.value.sourceValidBits == 24
                            else if (seekMode) decoders.any { it == "FFmpeg 9.1 FLAC" }
                            else decoders.size >= 3 && decoders.first() == "FFmpeg 9.1 FLAC" &&
                                decoders.any { it.startsWith("MediaCodec: ") } && decoders.last() == "FFmpeg 9.1 FLAC"
                        val closeCounts = synchronized(records) { records.map { it.closes } }
                        val closeOnce = (endSeek || captured.isNotEmpty()) && closeCounts.size == captured.size && closeCounts.all { it == 1 }
                        Log.i("ConfiguredFlacProbe", "result=${exact && middle && transitions == expectedTransitions && backendEvidence && closeOnce && playerError == null && (!seekMode || sought)} releaseMs=$releaseMs releaseError=${playerError?.errorCodeName} seekMode=$seekMode noTable=$noTable repeatCaf=$repeatCaf exactNative=$exact stockAudio=$middle transitions=$transitions opens=${captured.size} backends=$decoders closeOnce=$closeOnce")
                        finish()
                    }
                }
            }
            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                playerError = error
                Log.e("ConfiguredFlacProbe", "failed releasing=$releasing", error)
                if (longAlac && suppliedDefault && !releasing) {
                    val generic = handle.signalPath.value.lastSourceDecision?.status == dev.usbdac.player.SourceDecisionStatus.UNQUALIFIED && decoders.none { it.startsWith("FFmpeg") }
                    releasing = true; handle.release(); playback = null; releasing = false
                    Log.i("ConfiguredFlacProbe", "genericFactoryResult=$generic stockError=${error.errorCodeName}")
                    finish(); return
                }
                if (releasing) {
                    Thread.getAllStackTraces().entries
                        .filter { (thread, _) -> thread.name.contains("ExoPlayer") || thread.name.contains("usbdac", ignoreCase = true) }
                        .take(12).forEach { (thread, stack) ->
                            Log.e("ConfiguredFlacProbe", "releaseThread=${thread.name} state=${thread.state} stack=${stack.take(12).joinToString(" | ")}")
                        }
                } else finish()
            }
        })
        handle.player.setMediaItems(items); handle.player.prepare(); if (!seekMode) handle.player.play()
    }
    override fun onDestroy() {
        playback?.release(); playback = null
        probeScope.cancel()
        Log.i("ConfiguredFlacProbe", "closeCounts=${synchronized(records) { records.map { it.closes } }}")
        super.onDestroy()
    }
}
