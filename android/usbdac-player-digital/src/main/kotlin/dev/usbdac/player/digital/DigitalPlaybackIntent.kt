package dev.usbdac.player.digital

import java.util.concurrent.atomic.AtomicBoolean

/** Updated by the player coordinator for this generation, never read from Player on the playback thread. */
class DigitalPlaybackIntent(initialPlaying: Boolean = false) {
    private val playing = AtomicBoolean(initialPlaying)
    fun setPlaying(value: Boolean) { playing.set(value) }
    fun isPlaying(): Boolean = playing.get()
}
