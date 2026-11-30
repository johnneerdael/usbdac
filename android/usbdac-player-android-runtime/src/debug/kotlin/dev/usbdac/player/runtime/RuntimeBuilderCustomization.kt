package dev.usbdac.player.runtime

import android.content.Context
import dev.usbdac.player.UsbDacPlayer

/** Implemented only by the private named goal Activity; no process-global factory. */
interface SelectedUsbGoalHost {
    fun configureSelectedGoal(builder: UsbDacPlayer.Builder)
}

internal class RuntimeBuilderCustomization private constructor(private val host: SelectedUsbGoalHost) {
    fun matches(context: Context): Boolean = host === context
    fun configure(builder: UsbDacPlayer.Builder) = host.configureSelectedGoal(builder)
    companion object {
        fun capture(context: Context): RuntimeBuilderCustomization? =
            (context as? SelectedUsbGoalHost)?.let { RuntimeBuilderCustomization(it) }
    }
}
