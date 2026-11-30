package dev.usbdac.player.runtime

/** Bound once by the Rust image supplied by the application's own bootstrap. */
object RustPlaybackCallbacks {
    @JvmStatic external fun onEvent(runtimeToken: Long, playbackToken: Long, payload: ByteArray): Int
    @JvmStatic external fun onRetired(runtimeToken: Long, playbackToken: Long, sequence: Long, outcome: Int, receipt: ByteArray): Int
    @JvmStatic external fun onCleanup(runtimeToken: Long, playbackToken: Long, cleanupSequence: Long, proof: ByteArray): Int
}
