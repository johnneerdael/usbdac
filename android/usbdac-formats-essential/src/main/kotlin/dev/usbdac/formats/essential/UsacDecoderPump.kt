package dev.usbdac.formats.essential

import java.io.Closeable
import java.io.IOException

/** Serial decoder pump retaining each source access-unit boundary. */
internal class UsacDecoderPump(private val session: UsacNativeSession) : Closeable {
    private var ended = false
    private val capacity = session.inputCapacity()
    var initialized: Boolean = false
        private set

    /** Submit exactly one ASC or one original access unit. */
    fun submit(bytes: ByteArray): UsacNativeSession.Result {
        if (ended || bytes.isEmpty() || bytes.size > capacity) throw IOException("USAC input exceeds decoder capacity")
        val result = session.feed(bytes)
        initialized = result.initialized
        if (result.consumedBytes != bytes.size) throw IOException("USAC decoder did not consume the complete access unit")
        if (result.finished) ended = true
        return result
    }

    /** Input-over occurs only after the source reports its real end. */
    fun finish(): UsacNativeSession.Result? {
        if (ended) return null
        val result = session.feed(null, inputOver = true)
        if (!result.finished || result.frameCount != 0) throw IOException("USAC decoder did not complete its drain")
        ended = true
        return result
    }

    override fun close() = session.close()
}
