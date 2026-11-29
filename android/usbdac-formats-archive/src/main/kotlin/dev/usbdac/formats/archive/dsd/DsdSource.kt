package dev.usbdac.formats.archive.dsd

import dev.usbdac.CaptureChannelPosition
import java.io.Closeable
import java.io.IOException

/** Source-owned chronological MSB-first bits. Neither bytes nor counts imply PCM precision. */
internal data class DsdSourceDescriptor(val bitRate: Int, val positions: List<CaptureChannelPosition>,
    val validBitsPerChannel: Long, val codec: String, val sourceIdentity: String,
    val layoutFromCaller: Boolean = false) {
    init {
        require(bitRate > 0 && bitRate % 8 == 0 && positions.size in 1..8 && positions.distinct().size == positions.size &&
            validBitsPerChannel > 0 && codec.isNotBlank() && sourceIdentity.isNotBlank())
    }
    val channels: Int get() = positions.size
}
internal data class DsdSourceBlock(val epoch: Long, val firstSourceBit: Long, val validBitsPerChannel: Long,
    val firstBitInByte: Int, val interleavedMsb: ByteArray)
internal class DsdSourceFailure(val reason: String, cause: Throwable? = null) : IOException("DSD source: $reason", cause)
internal interface DsdSource : Closeable {
    val descriptor: DsdSourceDescriptor
    val supportsByteAlignedSeek: Boolean get() = false
    /** Activate only on the source worker after predecessor retirement. */
    fun activate(epoch: Long, firstBit: Long = 0)
    fun next(): DsdSourceBlock?
    fun seek(epoch: Long, firstBit: Long)
    fun cancel()
}
