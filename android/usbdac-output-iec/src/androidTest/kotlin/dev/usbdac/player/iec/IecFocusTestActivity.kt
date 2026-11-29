package dev.usbdac.player.iec

import android.app.Activity
import android.os.Bundle

/** Test APK only: gives the real focus-enabled Player a foreground window. */
class IecFocusTestActivity : Activity() {
    @Volatile var resumed=false; private set
    @Volatile var focused=false; private set
    override fun onCreate(savedInstanceState: Bundle?) { super.onCreate(savedInstanceState) }
    override fun onResume() { super.onResume(); resumed=true }
    override fun onPause() { resumed=false; super.onPause() }
    override fun onWindowFocusChanged(hasFocus: Boolean) { super.onWindowFocusChanged(hasFocus); focused=hasFocus }
}
