package dev.usbdac.sample.player

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import java.util.concurrent.Executor

class MainActivity : Activity() {
    private val mainExecutor = Executor { Handler(Looper.getMainLooper()).post(it) }
    private var generation = 0L
    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var controller: MediaController? = null
    private var pendingUri: Uri? = null
    private var restoredPending = false
    private var delivering = false
    private lateinit var open: Button
    private lateinit var play: Button
    private lateinit var pause: Button
    private lateinit var stop: Button
    private lateinit var status: TextView

    private val playerListener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            render(deliverPending())
        }
        override fun onPlayerError(error: PlaybackException) = render()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        actionBar?.hide()
        pendingUri = savedInstanceState?.getString(PENDING_URI)?.let(Uri::parse)
        restoredPending = pendingUri != null
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 24, 24, 24)
            setOnApplyWindowInsetsListener { view, insets ->
                @Suppress("DEPRECATION")
                view.setPadding(24 + insets.systemWindowInsetLeft, 24 + insets.systemWindowInsetTop,
                    24 + insets.systemWindowInsetRight, 24 + insets.systemWindowInsetBottom)
                insets
            }
        }
        fun button(label: String, action: () -> Unit): Button = Button(this).also {
            it.text = label
            it.setOnClickListener { action() }
            layout.addView(it, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        open = button("Open audio") { openDocument() }
        play = button("Play") {
            controller?.let { player ->
                if (player.playbackState == Player.STATE_IDLE && player.isCommandAvailable(Player.COMMAND_PREPARE)) player.prepare()
                player.play()
            }
        }
        pause = button("Pause") { controller?.pause() }
        stop = button("Stop") { controller?.stop() }
        status = TextView(this).also { layout.addView(it) }
        setContentView(layout)
        render()
    }

    override fun onStart() {
        super.onStart()
        val currentGeneration = ++generation
        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        val future = MediaController.Builder(this, token).setListener(object : MediaController.Listener {
            override fun onDisconnected(controller: MediaController) {
                if (generation == currentGeneration && this@MainActivity.controller === controller) {
                    controller.removeListener(playerListener)
                    this@MainActivity.controller = null
                    render("Disconnected")
                }
            }
        }).buildAsync()
        controllerFuture = future
        render("Connecting")
        future.addListener({
            if (generation != currentGeneration || controllerFuture !== future) return@addListener
            try {
                val connected = future.get()
                controller = connected
                connected.addListener(playerListener)
                render(deliverPending())
            } catch (_: Exception) {
                render("Connection failed")
            }
        }, mainExecutor)
    }

    override fun onStop() {
        ++generation
        controller?.removeListener(playerListener)
        controller = null
        val future = controllerFuture
        controllerFuture = null
        if (future != null) MediaController.releaseFuture(future)
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        pendingUri?.let { outState.putString(PENDING_URI, it.toString()) }
        super.onSaveInstanceState(outState)
    }

    private fun openDocument() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        try { startActivityForResult(intent, PICK_AUDIO) } catch (_: Exception) { render("Document picker unavailable") }
    }

    @Deprecated("Activity result API is used to keep the example dependency-free")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != PICK_AUDIO || resultCode != RESULT_OK) return
        val uri = data?.data
        val flags = data?.flags ?: 0
        val read = flags and Intent.FLAG_GRANT_READ_URI_PERMISSION
        if (uri == null || uri.scheme != "content" || read == 0 || flags and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION == 0) {
            render("Document read permission unavailable")
            return
        }
        try {
            contentResolver.takePersistableUriPermission(uri, read)
        } catch (error: SecurityException) {
            render("Could not retain document access (${error.javaClass.simpleName})")
            return
        }
        pendingUri = uri
        restoredPending = false
        render(deliverPending())
    }

    private fun deliverPending(): String? {
        if (delivering) return null
        val uri = pendingUri ?: return null
        val player = controller ?: return null
        delivering = true
        return try {
            if (!player.isCommandAvailable(Player.COMMAND_SET_MEDIA_ITEM) || !player.isCommandAvailable(Player.COMMAND_PREPARE) ||
                !player.isCommandAvailable(Player.COMMAND_PLAY_PAUSE)) return null
            if (restoredPending) {
                if (!player.isCommandAvailable(Player.COMMAND_GET_TIMELINE)) return null
                if (player.mediaItemCount != 0) {
                    pendingUri = null
                    restoredPending = false
                    return "Existing playback retained"
                }
            }
            player.pause()
            player.setMediaItem(MediaItem.fromUri(uri))
            // Once setMediaItem returns, do not submit this choice again even if prepare fails.
            pendingUri = null
            restoredPending = false
            player.prepare()
            null
        } catch (error: Exception) {
            "Selection failed (${error.javaClass.simpleName})"
        } finally {
            delivering = false
        }
    }

    private fun render(message: String? = null) {
        val player = controller
        open.isEnabled = player != null && player.isCommandAvailable(Player.COMMAND_SET_MEDIA_ITEM)
        val selected = player != null && player.mediaItemCount > 0
        play.isEnabled = selected && player!!.isCommandAvailable(Player.COMMAND_PLAY_PAUSE) &&
            (player.playbackState != Player.STATE_IDLE || player.isCommandAvailable(Player.COMMAND_PREPARE))
        pause.isEnabled = selected && player!!.isCommandAvailable(Player.COMMAND_PLAY_PAUSE)
        stop.isEnabled = selected && player!!.isCommandAvailable(Player.COMMAND_STOP)
        status.text = message ?: when {
            player == null -> "Disconnected"
            player.playerError != null -> "Playback error: ${player.playerError!!.errorCodeName}"
            pendingUri != null -> "Selection pending"
            !selected -> "No audio selected"
            player.isPlaying -> "Playing"
            player.playbackState == Player.STATE_BUFFERING -> "Buffering"
            player.playbackState == Player.STATE_ENDED -> "Ended"
            player.playbackState == Player.STATE_IDLE -> "Idle"
            else -> "Paused / ready"
        }
    }

    private companion object {
        const val PICK_AUDIO = 1
        const val PENDING_URI = "pending_uri"
    }
}
