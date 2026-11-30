package dev.usbdac.formats.essential

import java.nio.ByteBuffer
import java.nio.ByteOrder

internal data class HeaderFormatEvidence(val sampleRate: Int, val channels: Int, val validBits: Int, val durationFrames: Long, val cookie: ByteArray) {
    fun matches(descriptor: NativeDescriptor): Boolean = descriptor.codec == NativeCodec.ALAC &&
        descriptor.sampleRate == sampleRate && descriptor.channels == channels && descriptor.validBits == validBits &&
        descriptor.timeBaseNumerator == 1 && descriptor.timeBaseDenominator == sampleRate && descriptor.duration == durationFrames && descriptor.decoderData.contentEquals(cookie)
}

/** Internal wire data, never a cross-process native pointer or an externally advertised codec. */
internal data class NativeDescriptor(val codec: NativeCodec, val container: NativeContainer, val sampleRate: Int, val channels: Int, val validBits: Int,
    val timeBaseNumerator: Int, val timeBaseDenominator: Int, val duration: Long, val validFrames: Long, val remainder: Int, val decoderData: ByteArray,
    val waveMask: Int? = null, val layout: dev.usbdac.media3.PcmLayoutDescriptor? = null) {
    companion object {
        fun parse(wire: ByteArray): NativeDescriptor {
            if (wire.size < 56 || wire.size > 1024 * 1024 + 64) throw NativeFormatException("Descriptor size")
            val b = ByteBuffer.wrap(wire).order(ByteOrder.LITTLE_ENDIAN)
            val magic = ByteArray(4).also(b::get)
            val multi = magic.contentEquals("UFD5".toByteArray())
            if (!multi && !magic.contentEquals("UFD4".toByteArray())) throw NativeFormatException("Descriptor version")
            val codec = NativeCodec.fromWire(b.int); val container = NativeContainer.fromWire(b.int)
            val rate = b.int; val channels = b.int; val bits = b.int; val num = b.int; val den = b.int
            val duration = b.long; val valid = b.long; val remainder = b.int; val n = b.int
            if (multi && b.remaining() < 8) throw NativeFormatException("Descriptor layout size")
            val mask = if (multi) b.int else null; val revision = if (multi) b.int else 0
            val android = when (mask) { 0x003f -> 0x00fc; 0x060f -> 0x183c; 0x063f -> 0x18fc; else -> null }
            val layout = android?.let { dev.usbdac.media3.PcmLayouts.fromAndroidMask(it, dev.usbdac.media3.PcmLayoutEvidence.DECODER_CHANNEL_LAYOUT, revision.toLong()) }
            val qualified = if (multi) codec == NativeCodec.FLAC && container == NativeContainer.FLAC && channels in setOf(6, 8) &&
                bits in setOf(8, 12, 16, 20, 24, 32) && revision >= 0 && layout?.orderedChannels?.size == channels else NativeRegistry.accepts(codec, bits, channels)
            if (codec == NativeCodec.WAVPACK || container == NativeContainer.WAVPACK || rate !in 1..384000 || !qualified || num <= 0 || den <= 0 || n <= 0 || n != b.remaining() ||
                (container == NativeContainer.FLAC && codec != NativeCodec.FLAC) ||
                (container == NativeContainer.MOV && codec != NativeCodec.ALAC) ||
                (container == NativeContainer.CAF && (codec != NativeCodec.ALAC || valid <= 0 || duration != valid || remainder < 0 || num != 1 || den != rate)) ||
                (container != NativeContainer.CAF && (valid != -1L || remainder != 0)))
                throw NativeFormatException("Unsupported descriptor")
            return NativeDescriptor(codec, container, rate, channels, bits, num, den, duration, valid, remainder, ByteArray(n).also(b::get), mask, layout)
        }
    }
}

internal data class DecodedFrame(val pts: Long, val frames: Int, val pcm: ByteBuffer)

/** Validate frame boundaries before reading bytes supplied by the native backend. */
internal fun parseDecodedBlocks(wire: ByteArray, channels: Int, expectedMask: Int? = null): List<DecodedFrame> {
    if ((channels !in 1..2 && (channels !in setOf(6, 8) || expectedMask == null)) || wire.size !in 8..4 * 1024 * 1024) throw NativeFormatException("Decoded block size")
    val b = ByteBuffer.wrap(wire).order(ByteOrder.LITTLE_ENDIAN)
    val magic = ByteArray(4).also(b::get)
    val multi = magic.contentEquals("UFB2".toByteArray())
    if ((!multi && !magic.contentEquals("UFB1".toByteArray())) || multi != (expectedMask != null)) throw NativeFormatException("Decoded block version")
    val count = b.int
    if (count < 0 || count > (wire.size - 8) / 16) throw NativeFormatException("Decoded frame count")
    val frames = ArrayList<DecodedFrame>(count)
    repeat(count) {
        if (b.remaining() < (if (multi) 24 else 16)) throw NativeFormatException("Truncated decoded frame")
        val pts = b.long; val frameCount = b.int; val size = b.int
        if (multi && (b.int != expectedMask || b.int != 0)) throw NativeFormatException("Decoded layout changed")
        val expected = frameCount.toLong() * channels * 4
        if (frameCount <= 0 || expected > 4 * 1024 * 1024 || size.toLong() != expected || size > b.remaining())
            throw NativeFormatException("Decoded frame geometry")
        val pcm = b.slice().apply { limit(size) }.asReadOnlyBuffer()
        b.position(b.position() + size)
        frames += DecodedFrame(pts, frameCount, pcm)
    }
    if (b.hasRemaining()) throw NativeFormatException("Trailing decoded bytes")
    return frames
}
