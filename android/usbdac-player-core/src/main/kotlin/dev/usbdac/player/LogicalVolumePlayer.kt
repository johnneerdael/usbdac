package dev.usbdac.player

import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.DeviceInfo
import androidx.media3.common.FlagSet
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.roundToInt

/** Keeps the DAC's logical device controls available while Android owns its USB interface. */
@Suppress("DEPRECATION")
@OptIn(UnstableApi::class)
internal class LogicalVolumePlayer(
    player: Player,
    private val volume: LogicalDacVolumeSession,
    scope: CoroutineScope,
    private val onIntentChanged: (LogicalDacVolumeSession.Snapshot) -> Unit,
) : ForwardingPlayer(player) {
    private val handler = Handler(player.applicationLooper)
    private val listeners = CopyOnWriteArrayList<Player.Listener>()

    init {
        volume.snapshots.onEach {
            val publish = {
                val events = Player.Events(FlagSet.Builder().addAll(
                    Player.EVENT_DEVICE_INFO_CHANGED, Player.EVENT_AVAILABLE_COMMANDS_CHANGED,
                    Player.EVENT_DEVICE_VOLUME_CHANGED).build())
                listeners.forEach { listener ->
                    listener.onDeviceInfoChanged(deviceInfo)
                    listener.onAvailableCommandsChanged(availableCommands)
                    listener.onDeviceVolumeChanged(deviceVolume, isDeviceMuted)
                    listener.onEvents(this, events)
                }
            }
            if (Looper.myLooper() == applicationLooper) publish() else handler.post(publish)
        }.launchIn(scope)
    }

    override fun addListener(listener: Player.Listener) { listeners.add(listener); super.addListener(listener) }
    override fun removeListener(listener: Player.Listener) { listeners.remove(listener); super.removeListener(listener) }

    override fun getAvailableCommands(): Player.Commands = if (volume.current() == null) super.getAvailableCommands()
        else super.getAvailableCommands().buildUpon().addAll(
            Player.COMMAND_GET_DEVICE_VOLUME, Player.COMMAND_SET_DEVICE_VOLUME,
            Player.COMMAND_SET_DEVICE_VOLUME_WITH_FLAGS, Player.COMMAND_ADJUST_DEVICE_VOLUME,
            Player.COMMAND_ADJUST_DEVICE_VOLUME_WITH_FLAGS).build()

    override fun getDeviceInfo(): DeviceInfo = if (volume.current() == null) super.getDeviceInfo()
        else DeviceInfo.Builder(DeviceInfo.PLAYBACK_TYPE_REMOTE).setMinVolume(0).setMaxVolume(100).build()
    override fun getDeviceVolume(): Int = volume.current()?.let { (it.deviceLevel * 100).roundToInt() } ?: super.getDeviceVolume()
    override fun isDeviceMuted(): Boolean = volume.current()?.muted ?: super.isDeviceMuted()

    private fun update(level: Int, muted: Boolean) {
        volume.setDeviceIntent(level.coerceIn(0, 100) / 100f, muted)
        volume.current()?.let(onIntentChanged)
    }

    override fun setDeviceVolume(volume: Int) { if (this.volume.current() == null) super.setDeviceVolume(volume) else update(volume, isDeviceMuted) }
    override fun setDeviceVolume(volume: Int, flags: Int) { if (this.volume.current() == null) super.setDeviceVolume(volume, flags) else update(volume, isDeviceMuted) }
    override fun increaseDeviceVolume() { if (volume.current() == null) super.increaseDeviceVolume() else update(deviceVolume + 6, isDeviceMuted) }
    override fun increaseDeviceVolume(flags: Int) { if (volume.current() == null) super.increaseDeviceVolume(flags) else update(deviceVolume + 6, isDeviceMuted) }
    override fun decreaseDeviceVolume() { if (volume.current() == null) super.decreaseDeviceVolume() else update(deviceVolume - 6, isDeviceMuted) }
    override fun decreaseDeviceVolume(flags: Int) { if (volume.current() == null) super.decreaseDeviceVolume(flags) else update(deviceVolume - 6, isDeviceMuted) }
    override fun setDeviceMuted(muted: Boolean) { if (volume.current() == null) super.setDeviceMuted(muted) else update(deviceVolume, muted) }
    override fun setDeviceMuted(muted: Boolean, flags: Int) { if (volume.current() == null) super.setDeviceMuted(muted, flags) else update(deviceVolume, muted) }
}
