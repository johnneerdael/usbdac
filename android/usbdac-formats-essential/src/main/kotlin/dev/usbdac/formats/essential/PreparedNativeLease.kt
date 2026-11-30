package dev.usbdac.formats.essential

import java.io.Closeable
import java.io.IOException

/** Preflight owns a ready native transaction until exactly one period takes it. */
internal class PreparedNativeLease<T : Closeable>(private var value: T?) : Closeable {
    private enum class State { READY, TRANSFERRED, RELEASED }
    private var state = State.READY

    @Synchronized fun transfer(): T {
        if (state != State.READY) throw IOException("Native transaction is not available")
        val result = checkNotNull(value)
        value = null; state = State.TRANSFERRED
        return result
    }

    @Synchronized override fun close() {
        if (state != State.READY) return
        val previous = value
        value = null; state = State.RELEASED
        previous?.close()
    }
}
