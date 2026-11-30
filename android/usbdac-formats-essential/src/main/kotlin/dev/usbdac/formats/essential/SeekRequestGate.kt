package dev.usbdac.formats.essential

/** Atomically ties each requested position to the stream generation seen by the loader. */
internal class SeekRequestGate(private val lock: Any) {
    data class Claim(val positionUs: Long?, val generation: Long, val intentFence: Long?)
    private var pending: Long? = null
    private var pendingFence: Long? = null
    fun request(positionUs: Long, stream: NativeQueueStream?) = synchronized(lock) {
        stream?.reset()
        pending = positionUs
        pendingFence = null
    }
    fun associate(fence: Long?) = synchronized(lock) { if (pending != null) pendingFence = fence }
    fun hasPending(): Boolean = synchronized(lock) { pending != null }
    fun claim(stream: NativeQueueStream): Claim = synchronized(lock) {
        val position = pending; val fence = pendingFence; pending = null; pendingFence = null
        Claim(position, stream.generation(), fence)
    }
}
