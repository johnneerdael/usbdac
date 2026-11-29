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
import dev.usbdac.media3.OpenedOutput
import dev.usbdac.media3.OutputSource
import dev.usbdac.player.UsbDacPlayback
import dev.usbdac.player.UsbDacPlayer
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.flow.MutableStateFlow

/** Explicitly launched, debug-only configured-player PCM capture. No USB or AudioTrack opens. */
class RecordingProbeActivity : Activity() {
    private var playback: UsbDacPlayback? = null
    private val captured = ByteArrayOutputStream()
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.decorView.postDelayed({ if (!isFinishing) { Log.e("PlaybackProbe", "deadline expired"); finish() } }, 30000)
        if (intent.action != "dev.usbdac.media3.example.RUN_RECORDING_PROBE") { finish(); return }
        val pattern = intArrayOf(Int.MIN_VALUE, -1, 1, Int.MAX_VALUE, 0x01000001, 0x01000002, 0, -2)
        val frames = 24000
        val bytes = ByteBuffer.allocate(44 + frames * 8).order(ByteOrder.LITTLE_ENDIAN)
        bytes.put("RIFF".toByteArray()).putInt(36 + frames * 8).put("WAVEfmt ".toByteArray())
            .putInt(16).putShort(1).putShort(2).putInt(48000).putInt(384000).putShort(8).putShort(32)
            .put("data".toByteArray()).putInt(frames * 8)
        repeat(frames) { bytes.putInt(pattern[(it * 2) % pattern.size]).putInt(pattern[(it * 2 + 1) % pattern.size]) }
        val file = File(cacheDir, "signed32-probe.wav").also { it.writeBytes(bytes.array()) }
        val output = object : OutputSource {
            override fun open(request: StreamRequest): OpenedOutput {
                Log.i("RecordingProbe", "open=$request")
                check(request.sampleRate == 48000 && request.channels == 2 && request.bitDepth == 32 && request.encoding == dev.usbdac.StreamEncoding.PCM) { "Unexpected output format: $request" }
                val format = WriteFormat(request.sampleRate, request.channels, request.bitDepth / 8, request.bitDepth, request.sampleRate, request.encoding)
                val pcm = object : PcmOutput {
                    private var framesWritten = 0L
                    private var framesPresented = 0L
                    private var playing = true
                    private var lastTickNs = android.os.SystemClock.elapsedRealtimeNanos()
                    private fun updateClock() {
                        val now = android.os.SystemClock.elapsedRealtimeNanos()
                        if (playing) {
                            val elapsedFrames = (now - lastTickNs) * format.counterRateHz / 1_000_000_000L
                            val advanced = minOf(elapsedFrames, framesWritten - framesPresented)
                            framesPresented += advanced
                            if (advanced == elapsedFrames) lastTickNs += advanced * 1_000_000_000L / format.counterRateHz
                            else lastTickNs = now
                        } else lastTickNs = now
                    }
                    override val writableBytes: Int get() {
                        updateClock()
                        return ((format.counterRateHz / 10 - (framesWritten - framesPresented)).coerceAtLeast(0) * format.bytesPerFrame).toInt()
                    }
                    override fun write(buffer: ByteBuffer): Int {
                        val n = minOf(buffer.remaining(), writableBytes, 4096) / format.bytesPerFrame * format.bytesPerFrame
                        val data = ByteArray(n); buffer.get(data); synchronized(captured) { captured.write(data) }
                        framesWritten += n / format.bytesPerFrame
                        return n
                    }
                    override fun play() { updateClock(); playing = true; lastTickNs = android.os.SystemClock.elapsedRealtimeNanos() }
                    override fun pause() { updateClock(); playing = false }
                    override fun flush() { framesWritten = 0; framesPresented = 0; lastTickNs = android.os.SystemClock.elapsedRealtimeNanos() }
                    override fun drain() = Unit
                    override val isDrained: Boolean get() { updateClock(); return framesPresented == framesWritten }
                    override val playedFrames: Long get() { updateClock(); return framesPresented }
                    override val latencyFrames: Long get() { updateClock(); return framesWritten - framesPresented }
                    override val bitPerfect = MutableStateFlow<BitPerfectState>(BitPerfectState.Unverifiable("memory capture"))
                    override fun close() { Log.i("RecordingProbe", "output closed") }
                }
                return OpenedOutput(pcm, format, request)
            }
            override fun close(output: OpenedOutput) = output.output.close()
            override fun takeLookAgain() = false
            override fun setVolumeMultiplier(multiplier: Float) = Unit
        }
        val handle = UsbDacPlayer.Builder(this).setPcmOutputSource(output).build(); playback = handle
        val item = MediaItem.fromUri(android.net.Uri.fromFile(file))
        handle.player.addListener(object : Player.Listener {
            var transitions = 0
            var timelineOk = true
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                transitions++
                val position = handle.player.currentPosition
                if (position !in 0..150) timelineOk = false
                Log.i("RecordingProbe", "transition=$transitions position=$position timelineOk=$timelineOk")
            }
            override fun onPlaybackStateChanged(state: Int) {
                Log.i("RecordingProbe", "state=$state position=${handle.player.currentPosition} report=${handle.signalPath.value}")
                if (state == Player.STATE_ENDED) {
                    val data = synchronized(captured) { captured.toByteArray() }
                    val payload = bytes.array().copyOfRange(44, bytes.capacity())
                    val expected = payload + payload
                    val finalPosition = handle.player.currentPosition
                    val ok = data.contentEquals(expected) && transitions == 2 && timelineOk && finalPosition in 450..650
                    Log.i("RecordingProbe", "result=$ok bytes=${data.size} expected=${expected.size} ordered_exact=${data.contentEquals(expected)} transitions=$transitions finalPosition=$finalPosition timelineOk=$timelineOk")
                    finish()
                }
            }
            override fun onPlayerError(error: androidx.media3.common.PlaybackException) { Log.e("RecordingProbe", "failed", error); finish() }
        })
        handle.player.setMediaItems(listOf(item, item)); handle.player.prepare(); handle.player.play()
    }
    override fun onDestroy() { playback?.release(); playback = null; super.onDestroy() }
}
