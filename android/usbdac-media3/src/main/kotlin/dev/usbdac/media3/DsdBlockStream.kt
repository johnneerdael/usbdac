package dev.usbdac.media3

import androidx.media3.common.util.UnstableApi
import dev.usbdac.CaptureChannelPosition
import java.nio.ByteBuffer

/** Distinct track MIME: bytes are chronological original DSD, never PCM samples. */
@UnstableApi
const val ORIGINAL_DSD_MIME: String = "audio/x-usbdac-original-dsd"

/** Frozen source identity and bit-domain geometry, with no inferred PCM precision. */
@UnstableApi
class DsdStreamDescriptor(val sourceIdentity: String, val bitRateHz: Int,
    positions: List<CaptureChannelPosition>, val validBitsPerChannel: Long, val codec: String) {
    val positions: List<CaptureChannelPosition> = java.util.Collections.unmodifiableList(positions.toList())
    init {
        require(sourceIdentity.isNotBlank() && sourceIdentity.length <= 1024 && bitRateHz > 0 && bitRateHz % 8 == 0 &&
            this.positions.size in 1..8 && this.positions.distinct().size == this.positions.size &&
            validBitsPerChannel > 0 && codec.isNotBlank() && codec.length <= 128)
    }
}

/** Copied, interleaved chronological MSB-first lanes, never more than 64 KiB. */
@UnstableApi
class DsdStreamBlock(val sourceEpoch: Long, val firstSourceBit: Long, val validBitsPerChannel: Long,
    val firstBitInByte: Int, bytes: ByteArray, val channels: Int) {
    private val saved = bytes.copyOf()
    init {
        require(sourceEpoch > 0 && firstSourceBit >= 0 && validBitsPerChannel in 1..(Long.MAX_VALUE - 14) && firstBitInByte in 0..7 &&
            channels in 1..8 && saved.size in 1..65536 &&
            saved.size.toLong() == ((firstBitInByte.toLong() + validBitsPerChannel + 7) / 8) * channels)
    }
    fun bytes(): ByteBuffer = ByteBuffer.wrap(saved).asReadOnlyBuffer()
}

@UnstableApi
sealed interface DsdBlockRead {
    data object Waiting : DsdBlockRead
    data class Block(val value: DsdStreamBlock) : DsdBlockRead
    data object End : DsdBlockRead
    data class Failure(val reason: String) : DsdBlockRead {
        init { require(reason.isNotBlank() && reason.length <= 256) }
    }
}

/** Nonblocking queue; the media-period loader remains the sole DSD source worker. */
@UnstableApi
interface DsdBlockStream : NativeBackendRetirementStream {
    fun dsdDescriptor(expected: NativePcmOccurrence): DsdStreamDescriptor?
    fun pollDsdBlock(expected: NativePcmOccurrence): DsdBlockRead
}
