package dev.usbdac.sample.player
import android.content.Context
import dev.usbdac.player.UsbDacPlayback
import dev.usbdac.player.UsbDacPlayer
object PlayerModule {
    fun player(context: Context, settings: DirectOutputSettings = DirectOutputSettings()): UsbDacPlayback =
        UsbDacPlayer.Builder(context).setPlaybackExtension(dev.usbdac.player.standard.StandardFormats(context)).setSdkOutputPolicy(settings.toPolicy()).setWakeMode(androidx.media3.common.C.WAKE_MODE_NETWORK).build()
}
