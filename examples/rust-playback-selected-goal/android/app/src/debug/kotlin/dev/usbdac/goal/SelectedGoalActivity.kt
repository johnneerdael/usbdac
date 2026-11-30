package dev.usbdac.goal

import android.app.NativeActivity
import dev.usbdac.SelectedUsbGoalTransport
import dev.usbdac.player.DebugSelectorBridge
import dev.usbdac.player.UsbDacPlayer
import dev.usbdac.player.runtime.SelectedUsbGoalHost

/** Private debug APK only; one Activity owns one software link and one runtime. */
class SelectedGoalActivity : NativeActivity(), SelectedUsbGoalHost {
    private val transport = SelectedUsbGoalTransport()
    @Volatile private var resumed = false
    @Volatile private var focused = false
    override fun onResume() { super.onResume(); resumed = true }
    override fun onPause() { resumed = false; super.onPause() }
    override fun onWindowFocusChanged(hasFocus: Boolean) { super.onWindowFocusChanged(hasFocus); focused = hasFocus }
    override fun configureSelectedGoal(builder: UsbDacPlayer.Builder) {
        transport.permitted = !intent.getBooleanExtra("deny", false)
        DebugSelectorBridge.install(builder) { _, policy -> transport.selector(policy) }
    }
    fun goalFocused(): Boolean = resumed && focused
    fun goalChannels(): Int = intent.getIntExtra("channels", 2)
    fun goalMask(): Int = intent.getIntExtra("mask", 3)
    fun goalDenied(): Boolean = intent.getBooleanExtra("deny", false)
    fun goalAccepted(): ByteArray = transport.acceptedBytes()
    fun goalOpens(): Int = transport.opens
    fun goalCloses(): Int = transport.closes
}
