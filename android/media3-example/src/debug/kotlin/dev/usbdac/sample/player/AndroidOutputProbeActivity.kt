package dev.usbdac.sample.player

import android.app.Activity
import android.os.Bundle
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import dev.usbdac.player.UsbDacPlayback
import dev.usbdac.player.UsbDacPlayer
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Explicit no-DAC stock AudioTrack path through the configured player. */
class AndroidOutputProbeActivity : Activity() {
    private var playback: UsbDacPlayback? = null
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (intent.action != "dev.usbdac.media3.example.RUN_ANDROID_PROBE") { finish(); return }
        window.decorView.postDelayed({ if (!isFinishing) { Log.e("AndroidProbe", "deadline expired"); finish() } }, 30000)
        val frames = 48000
        val bytes = ByteBuffer.allocate(44 + frames * 4).order(ByteOrder.LITTLE_ENDIAN)
        bytes.put("RIFF".toByteArray()).putInt(36 + frames * 4).put("WAVEfmt ".toByteArray())
            .putInt(16).putShort(1).putShort(2).putInt(48000).putInt(192000).putShort(4).putShort(16)
            .put("data".toByteArray()).putInt(frames * 4)
        repeat(frames) { val value = if (it % 100 < 50) 4000.toShort() else (-4000).toShort(); bytes.putShort(value).putShort(value) }
        val file = File(cacheDir, "android-output-probe.wav").also { it.writeBytes(bytes.array()) }
        val handle = UsbDacPlayer.Builder(this).setAndroidPcmOutput().build(); playback = handle
        handle.player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                val report = handle.signalPath.value
                Log.i("AndroidProbe", "state=$state position=${handle.player.currentPosition} report=$report")
                if (state == Player.STATE_ENDED) { Log.i("AndroidProbe", "audioTrackInitialized=${report.audioTrackEncoding != null}"); finish() }
            }
            override fun onPlayerError(error: androidx.media3.common.PlaybackException) { Log.e("AndroidProbe", "failed", error); finish() }
        })
        handle.player.setMediaItem(MediaItem.fromUri(android.net.Uri.fromFile(file)))
        handle.player.prepare(); handle.player.play()
    }
    override fun onDestroy() { playback?.release(); playback = null; super.onDestroy() }
}
