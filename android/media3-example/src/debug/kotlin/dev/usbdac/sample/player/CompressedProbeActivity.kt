package dev.usbdac.sample.player

import android.app.Activity
import android.os.Bundle
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import dev.usbdac.player.UsbDacPlayback
import dev.usbdac.player.UsbDacPlayer
import java.io.File

/** Explicit debug-only stock extractor/decoder and AudioTrack probe for generated MP3 and AAC. */
class CompressedProbeActivity : Activity() {
    private var playback: UsbDacPlayback? = null
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (intent.action != "dev.usbdac.media3.example.RUN_COMPRESSED_PROBE") { finish(); return }
        window.decorView.postDelayed({ if (!isFinishing) { Log.e("CompressedProbe", "deadline expired"); finish() } }, 30000)
        val names = listOf("probe.mp3", "probe.m4a")
        val items = names.map { name ->
            val file = File(cacheDir, name)
            assets.open(name).use { input -> file.outputStream().use { input.copyTo(it) } }
            MediaItem.fromUri(android.net.Uri.fromFile(file))
        }
        val handle = UsbDacPlayer.Builder(this).setAndroidPcmOutput().build(); playback = handle
        handle.player.addListener(object : Player.Listener {
            var transitions = 0
            var positionOk = true
            val selectedMimes = mutableSetOf<String>()
            override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
                for (group in tracks.groups) for (index in 0 until group.length) {
                    if (group.isTrackSelected(index)) group.getTrackFormat(index).sampleMimeType?.let { selectedMimes.add(it) }
                }
                Log.i("CompressedProbe", "selectedMimes=$selectedMimes")
            }
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                transitions++
                val position = handle.player.currentPosition
                if (position !in 0..200) positionOk = false
                Log.i("CompressedProbe", "transition=$transitions position=$position")
            }
            override fun onPlaybackStateChanged(state: Int) {
                val report = handle.signalPath.value
                Log.i("CompressedProbe", "state=$state index=${handle.player.currentMediaItemIndex} position=${handle.player.currentPosition} report=$report")
                if (state == Player.STATE_ENDED) {
                    val position = handle.player.currentPosition
                    val ok = transitions == 2 && positionOk && position in 850..1200 && report.audioTrackEncoding != null && selectedMimes.containsAll(listOf("audio/mpeg", "audio/mp4a-latm"))
                    Log.i("CompressedProbe", "result=$ok finalPosition=$position transitions=$transitions selectedMimes=$selectedMimes")
                    finish()
                }
            }
            override fun onPlayerError(error: androidx.media3.common.PlaybackException) { Log.e("CompressedProbe", "failed", error); finish() }
        })
        handle.player.setMediaItems(items); handle.player.prepare(); handle.player.play()
    }
    override fun onDestroy() { playback?.release(); playback = null; super.onDestroy() }
}
