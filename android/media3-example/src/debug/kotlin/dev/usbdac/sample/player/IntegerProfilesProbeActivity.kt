package dev.usbdac.sample.player

import android.app.Activity
import android.os.Bundle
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
import dev.usbdac.player.SourceDecisionStatus
import dev.usbdac.player.UsbDacPlayback
import dev.usbdac.player.UsbDacPlayer
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import kotlinx.coroutines.flow.MutableStateFlow

/** Independent analytical reference vectors through configured production source/renderer/sink. */
class IntegerProfilesProbeActivity : Activity() {
    private data class Case(val file: String, val bits: Int, val codec: String, val seek: Boolean = false)
    private val cases = listOf(8, 12, 16, 20, 24, 32).map { Case("flac$it.flac", it, "FLAC") } +
        listOf(16, 24, 32).flatMap { bits -> listOf(Case("alac$bits.m4af", bits, "ALAC"), Case("alac$bits.caff", bits, "ALAC")) } +
        listOf(Case("alac24.m4af", 24, "ALAC", true), Case("alac24.caff", 24, "ALAC", true))
    private var playback: UsbDacPlayback? = null
    private var index = 0
    private var failed = 0
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (intent.action != "dev.usbdac.media3.example.RUN_INTEGER_PROFILES_PROBE") { finish(); return }
        window.decorView.postDelayed({ if (!isFinishing) { Log.e("IntegerProfiles", "deadline expired index=$index"); finish() } }, 60000)
        runNext()
    }
    private fun runNext() {
        if (index == cases.size) { Log.i("IntegerProfiles", "complete=true cases=${cases.size} failed=$failed"); finish(); return }
        val case = cases[index]
        val source = assets.open("expanded/${case.file}").use { it.readBytes() }
        val reference = assets.open("expanded/ref${case.bits}.pcm").use { it.readBytes() }
        val file = File(cacheDir, "integer-case-$index").also { it.writeBytes(source) }
        val bytes = ByteArrayOutputStream(); var closes = 0; var opens = 0; var requestBits = -1
        val target = object : OutputSource {
            override fun open(request: StreamRequest): OpenedOutput {
                opens++; requestBits = request.bitDepth
                val format = WriteFormat(request.sampleRate, request.channels, request.bitDepth / 8, request.bitDepth, request.sampleRate, request.encoding)
                val pcm = object : PcmOutput {
                    var frames = 0L
                    override val writableBytes get() = 4096
                    override fun write(buffer: ByteBuffer): Int {
                        val n = minOf(buffer.remaining(), 4096) / format.bytesPerFrame * format.bytesPerFrame
                        val copy = ByteArray(n); buffer.get(copy); synchronized(bytes) { bytes.write(copy) }; frames += n / format.bytesPerFrame
                        return n
                    }
                    override fun play() = Unit
                    override fun pause() = Unit
                    override fun flush() { frames = 0; if (case.seek) synchronized(bytes) { bytes.reset() } }
                    override fun drain() = Unit
                    override val isDrained get() = true
                    override val playedFrames get() = frames
                    override val latencyFrames get() = 0L
                    override val bitPerfect = MutableStateFlow<BitPerfectState>(BitPerfectState.Unverifiable("memory profile probe"))
                    override fun close() { closes++ }
                }
                return OpenedOutput(pcm, format, request)
            }
            override fun close(output: OpenedOutput) = output.output.close()
            override fun takeLookAgain() = false
            override fun setVolumeMultiplier(multiplier: Float) = Unit
        }
        val handle = UsbDacPlayer.Builder(this).setPlaybackExtension(EssentialFormats()).setPcmOutputSource(target).build()
        playback = handle
        handle.player.addListener(object : Player.Listener {
            var sought = false
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY && case.seek && !sought) { sought = true; handle.player.seekTo(8); handle.player.play() }
                if (state == Player.STATE_ENDED) {
                    val actual = synchronized(bytes) { bytes.toByteArray() }
                    val expected = if (case.seek) reference.copyOfRange(384 * 8, reference.size) else reference
                    val report = handle.signalPath.value
                    val firstMismatch = (0 until minOf(actual.size, expected.size)).firstOrNull { actual[it] != expected[it] }
                        ?: if (actual.size != expected.size) minOf(actual.size, expected.size) else -1
                    window.decorView.post {
                        handle.release(); playback = null
                        val ok = actual.contentEquals(expected) && requestBits == 32 && opens == 1 && closes == 1 &&
                            report.decoderName == "FFmpeg 9.1 ${case.codec}" && report.sourceMime == "audio/${case.codec.lowercase()}" &&
                            report.sourceValidBits == case.bits && report.lastSourceDecision?.status == SourceDecisionStatus.NATIVE_CANDIDATE &&
                            (!case.seek || sought)
                        if (!ok) failed++
                        Log.i("IntegerProfiles", "case=${case.file} seek=${case.seek} result=$ok actual=${actual.size} expected=${expected.size} firstMismatch=$firstMismatch opens=$opens closes=$closes report=$report")
                        index++; runNext()
                    }
                }
            }
            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                Log.e("IntegerProfiles", "case=${case.file} seek=${case.seek} failed", error); failed++
                window.decorView.post { handle.release(); playback = null; index++; runNext() }
            }
        })
        handle.player.setMediaItem(MediaItem.fromUri(android.net.Uri.fromFile(file)))
        handle.player.prepare(); if (!case.seek) handle.player.play()
    }
    override fun onDestroy() { playback?.release(); playback = null; super.onDestroy() }
}
