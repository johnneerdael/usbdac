package dev.usbdac.player.runtime

import android.content.Context
import dev.usbdac.player.UsbDacPlayer

/** Release runtime has no test construction hook. */
internal class RuntimeBuilderCustomization private constructor() {
    fun matches(context: Context): Boolean = false
    fun configure(builder: UsbDacPlayer.Builder): Unit = Unit
    companion object { fun capture(context: Context): RuntimeBuilderCustomization? = null }
}
