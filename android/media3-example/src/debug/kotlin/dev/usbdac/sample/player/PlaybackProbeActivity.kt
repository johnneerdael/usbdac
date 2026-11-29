package dev.usbdac.sample.player

import android.app.Activity
import android.content.ComponentName
import android.os.Bundle
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Debug-only normal service/controller path, using deterministic locally generated PCM. */
class PlaybackProbeActivity : Activity() {
    private var controller: MediaController? = null
    private var future: com.google.common.util.concurrent.ListenableFuture<MediaController>? = null
    private var stopped = false
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.decorView.postDelayed({ if (!isFinishing) { Log.e("PlaybackProbe", "deadline expired"); finish() } }, 30000)
        if (intent.action != "dev.usbdac.media3.example.RUN_PLAYBACK_PROBE") { finish(); return }
        val wav = File(cacheDir, "service-probe.wav")
        val frames = 48000
        val bytes = ByteBuffer.allocate(44 + frames * 4).order(ByteOrder.LITTLE_ENDIAN)
        bytes.put("RIFF".toByteArray()).putInt(36 + frames * 4).put("WAVEfmt ".toByteArray())
            .putInt(16).putShort(1).putShort(2).putInt(48000).putInt(192000).putShort(4).putShort(16)
            .put("data".toByteArray()).putInt(frames * 4)
        repeat(frames) { val sample = if (it % 100 < 50) 4000.toShort() else (-4000).toShort(); bytes.putShort(sample).putShort(sample) }
        wav.writeBytes(bytes.array())
        val future = MediaController.Builder(this, SessionToken(this, ComponentName(this, PlaybackService::class.java))).buildAsync()
        this.future = future
        future.addListener({
            if (stopped) { MediaController.releaseFuture(future); return@addListener }
            val player = future.get(); controller = player
            player.addListener(object : Player.Listener {
                private var sought = false
                override fun onPlaybackStateChanged(playbackState: Int) {
                    Log.i("PlaybackProbe", "state=$playbackState position=${player.currentPosition} error=${player.playerError}")
                    if (playbackState == Player.STATE_ENDED) finish()
                    if (playbackState == Player.STATE_READY && !sought) { sought = true; player.seekTo(250) }
                }
                override fun onPlayerError(error: androidx.media3.common.PlaybackException) { Log.e("PlaybackProbe", "playback failed", error) }
            })
            player.setMediaItem(MediaItem.fromUri(android.net.Uri.fromFile(wav)))
            player.prepare(); player.play()
        }, mainExecutor)
    }
    override fun onDestroy() { stopped = true; future?.let { MediaController.releaseFuture(it) }; future = null; controller = null; super.onDestroy() }
}
