package dev.usbdac.player

import android.content.Context
import dev.usbdac.OutputPolicy
import dev.usbdac.OutputSelector

/** Test-only Builder injection; release artifacts contain no bridge. */
object DebugSelectorBridge {
    fun install(builder: UsbDacPlayer.Builder, factory: (Context, OutputPolicy) -> OutputSelector): UsbDacPlayer.Builder =
        builder.apply { selectorFactory = factory }
}
