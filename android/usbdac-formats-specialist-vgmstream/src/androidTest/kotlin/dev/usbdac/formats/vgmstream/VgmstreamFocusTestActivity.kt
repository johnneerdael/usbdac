package dev.usbdac.formats.vgmstream

import android.app.Activity
import android.os.SystemClock
import java.util.ArrayDeque

/** Instrumentation APK only; supplies a real foreground window to the Player. */
class VgmstreamFocusTestActivity : Activity() {
    @Volatile var resumed = false; private set
    @Volatile var focused = false; private set
    private val history = ArrayDeque<String>()
    private fun record(value: String) { synchronized(history) {
        if (history.size == 64) history.removeFirst()
        history.addLast("${SystemClock.elapsedRealtime()}:$value")
    } }
    fun focusTrace(): List<String> = synchronized(history) { history.toList() }
    override fun onResume() { super.onResume(); resumed = true; record("resume") }
    override fun onPause() { resumed = false; record("pause"); super.onPause() }
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus); focused = hasFocus; record("windowFocus=$hasFocus")
    }
}
