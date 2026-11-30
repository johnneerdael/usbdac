package dev.usbdac.sample.player
import android.content.Intent
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import dev.usbdac.player.UsbDacPlayback
class PlaybackService : MediaSessionService() {
    private lateinit var playback: UsbDacPlayback
    private var session: MediaSession? = null
    override fun onCreate() {
        super.onCreate()
        playback = PlayerModule.player(this)
        session = MediaSession.Builder(this, playback.player).build()
    }
    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session
    override fun onTaskRemoved(rootIntent: Intent?) {
        if (!playback.player.playWhenReady || playback.player.mediaItemCount == 0) stopSelf()
    }
    override fun onDestroy() {
        session?.release(); session = null
        playback.release()
        super.onDestroy()
    }
}
