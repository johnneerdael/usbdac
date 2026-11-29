package dev.usbdac

import android.app.Activity

/** Test APK only: supplies a foreground window to the configured Player. */
class SelectedUsbFocusActivity : Activity() {
    @Volatile var resumed = false; private set
    @Volatile var focused = false; private set
    override fun onResume() { super.onResume(); resumed = true }
    override fun onPause() { resumed = false; super.onPause() }
    override fun onWindowFocusChanged(hasFocus: Boolean) { super.onWindowFocusChanged(hasFocus); focused = hasFocus }
}
