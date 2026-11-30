package dev.usbdac.player

import android.os.Looper
import android.os.Handler
import androidx.media3.common.Player
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Result is separate from command queue acceptance. */
enum class PlayerControlResult { APPLIED, UNSUPPORTED, UNAVAILABLE, REJECTED, STALE, PENDING }
data class PlayerOutputControlSnapshot(val revision: Long = 0, val playerGain: Float = 1f, val playerMuted: Boolean = false,
    val deviceFraction: Double? = null, val deviceDb: Double? = null, val deviceMuted: Boolean? = null)

/** One player-scoped intent owner; all calls run on the player application looper. */
class PlayerOutputControls internal constructor(private val player: Player, private val controller: PlayerOutputController?,
    private val afterPlayerGain: ((() -> Unit) -> Boolean), private val encodedMayBeActive: () -> Boolean = { false }) {
    private val mutable = MutableStateFlow(PlayerOutputControlSnapshot())
    private val handler = Handler(player.applicationLooper)
    private var completionListener: ((Long, PlayerControlResult) -> Unit)? = null
    fun setAsyncCompletionListener(listener: ((Long, PlayerControlResult) -> Unit)?) {
        check(Looper.myLooper() == player.applicationLooper); completionListener = listener
    }
    private fun track(revision: Long, future: java.util.concurrent.CompletableFuture<PlayerDeviceControlResult>): PlayerControlResult {
        future.whenComplete { value, error ->
            val result = if (error != null || value == null) PlayerControlResult.UNAVAILABLE else when (value) {
                is PlayerDeviceControlResult.Applied -> PlayerControlResult.APPLIED
                is PlayerDeviceControlResult.Superseded -> PlayerControlResult.STALE
                is PlayerDeviceControlResult.Unavailable -> PlayerControlResult.UNAVAILABLE
                is PlayerDeviceControlResult.Unsupported -> PlayerControlResult.UNSUPPORTED
                is PlayerDeviceControlResult.Rejected -> PlayerControlResult.REJECTED
            }
            handler.post { completionListener?.invoke(revision, result) }
        }
        return PlayerControlResult.PENDING
    }
    val snapshots: StateFlow<PlayerOutputControlSnapshot> get() = mutable
    private fun mutate(revision: Long, change: (PlayerOutputControlSnapshot) -> PlayerOutputControlSnapshot): PlayerOutputControlSnapshot? {
        check(Looper.myLooper() == player.applicationLooper)
        if (revision <= mutable.value.revision || revision <= 0) return null
        return change(mutable.value).copy(revision = revision).also { mutable.value = it }
    }
    internal fun effectiveGain(): Float = mutable.value.let { if (it.playerMuted) 0f else it.playerGain }
    internal fun onEncodedLegChanged(encoded: Boolean) {
        check(Looper.myLooper() == player.applicationLooper)
        if (encoded && (mutable.value.playerMuted || mutable.value.playerGain != 1f)) player.pause()
    }
    private fun applyGain(snapshot: PlayerOutputControlSnapshot, reportCompletion: Boolean = true): PlayerControlResult {
        if (encodedMayBeActive() && (snapshot.playerMuted || snapshot.playerGain != 1f)) {
            player.pause()
            // Store the application intent in Media3; its effective focus-adjusted message
            // is replayed by the router on the next PCM renderer.
            player.volume = if (snapshot.playerMuted) 0f else snapshot.playerGain
            return PlayerControlResult.UNAVAILABLE
        }
        player.volume = if (snapshot.playerMuted) 0f else snapshot.playerGain
        val scheduled = afterPlayerGain {
            if (reportCompletion) {
                val current = mutable.value
                when {
                    current.revision != snapshot.revision -> completionListener?.invoke(snapshot.revision, PlayerControlResult.STALE)
                    encodedMayBeActive() && (current.playerMuted || current.playerGain != 1f) -> completionListener?.invoke(snapshot.revision, PlayerControlResult.UNAVAILABLE)
                    controller?.logicalVolume?.current() == null -> completionListener?.invoke(snapshot.revision, PlayerControlResult.APPLIED)
                    else -> controller?.requestPlayerGainConfirmation()?.let { track(snapshot.revision, it) }
                        ?: completionListener?.invoke(snapshot.revision, PlayerControlResult.UNAVAILABLE)
                }
            }
        }
        return if (scheduled) PlayerControlResult.PENDING else PlayerControlResult.UNAVAILABLE
    }
    internal fun setPlayerGainFromPlayer(gain: Float): PlayerControlResult {
        check(Looper.myLooper() == player.applicationLooper)
        if (mutable.value.revision == Long.MAX_VALUE) return PlayerControlResult.REJECTED
        return setPlayerGain(mutable.value.revision + 1, gain)
    }
    fun setPlayerGain(revision: Long, gain: Float): PlayerControlResult {
        if (!gain.isFinite() || gain !in 0f..1f) return PlayerControlResult.REJECTED
        return applyGain(mutate(revision) { it.copy(playerGain = gain) } ?: return PlayerControlResult.STALE)
    }
    fun setPlayerMuted(revision: Long, muted: Boolean): PlayerControlResult {
        return applyGain(mutate(revision) { it.copy(playerMuted = muted) } ?: return PlayerControlResult.STALE)
    }
    fun setDeviceFraction(revision: Long, fraction: Double): PlayerControlResult {
        if (!fraction.isFinite() || fraction !in 0.0..1.0) return PlayerControlResult.REJECTED
        val owner = controller
        val current = owner?.logicalVolume?.current()
        if (owner == null || current == null) { mutate(revision) { it } ?: return PlayerControlResult.STALE; return PlayerControlResult.UNAVAILABLE }
        mutate(revision) { it.copy(deviceFraction = fraction, deviceDb = null) } ?: return PlayerControlResult.STALE
        return track(revision, owner.requestDeviceIntent(level = fraction.toFloat()))
    }
    fun setDeviceDb(revision: Long, db: Double): PlayerControlResult {
        if (!db.isFinite()) return PlayerControlResult.REJECTED
        val owner = controller
        val range = owner?.logicalVolume?.current()?.hardwareRange
        if (owner == null || range == null) { mutate(revision) { it } ?: return PlayerControlResult.STALE; return PlayerControlResult.UNAVAILABLE }
        if (db !in range.minDb..range.maxDb) return PlayerControlResult.REJECTED
        mutate(revision) { it.copy(deviceDb = db, deviceFraction = null) } ?: return PlayerControlResult.STALE
        return track(revision, owner.requestDeviceIntent(db = db))
    }
    fun setDeviceMuted(revision: Long, muted: Boolean): PlayerControlResult {
        val owner = controller
        val current = owner?.logicalVolume?.current()
        if (owner == null || current == null) { mutate(revision) { it } ?: return PlayerControlResult.STALE; return PlayerControlResult.UNAVAILABLE }
        if (current.lastHardware?.muted == null) { mutate(revision) { it } ?: return PlayerControlResult.STALE; return PlayerControlResult.UNSUPPORTED }
        mutate(revision) { it.copy(deviceMuted = muted) } ?: return PlayerControlResult.STALE
        return track(revision, owner.requestDeviceIntent(muted = muted))
    }
}
