package dev.usbdac.formats.essential

import dev.usbdac.media3.NativePcmNumericKind
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** A demuxed codec description; a format-specific admission must bind the codec and numeric geometry. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class GeneralCodecDescriptor private constructor(val codecId: Int, val sampleRate: Int, val channels: Int,
    val bits: Int, val timeNumerator: Int, val timeDenominator: Int, val duration: Long,
    val blockAlign: Int, val codedBits: Int, val profile: Int, val codecTag: Int, val initialPadding: Int, val trailingPadding: Int, val bitRate: Long, extra: ByteArray) {
    private val codecData = extra.copyOf()
    fun extraData(): ByteArray = codecData.copyOf()
    fun decoderWire(expectedCodecId: Int, validBits: Int, numeric: NativePcmNumericKind, allowTakUnspecified: Boolean = false,
        admittedRate: Int = sampleRate, admittedChannels: Int = channels): ByteArray {
        if (expectedCodecId != codecId || (bits != 0 && numeric == NativePcmNumericKind.SIGNED_MSB_INT32 && bits != validBits) ||
            admittedRate !in 1..384000 || admittedChannels !in 1..2 ||
            (sampleRate != 0 && sampleRate != admittedRate) || (channels != 0 && channels != admittedChannels) ||
            initialPadding != 0 || trailingPadding != 0 || (numeric == NativePcmNumericKind.SIGNED_MSB_INT32 && validBits !in setOf(8, 12, 16, 20, 24, 32)) ||
            (numeric == NativePcmNumericKind.IEEE_FLOAT32 && validBits != 32)) throw IOException("General codec does not match admitted geometry")
        return ByteBuffer.allocate(80 + codecData.size).order(ByteOrder.LITTLE_ENDIAN).put("UFG2".toByteArray())
            .putInt(codecId).putInt(admittedRate).putInt(admittedChannels).putInt(validBits).putInt(timeNumerator).putInt(timeDenominator)
            .putLong(duration).putInt(codecData.size).putInt(if (numeric == NativePcmNumericKind.SIGNED_MSB_INT32) 1 else 2)
            .putInt(blockAlign).putInt(codedBits).putInt(profile).putInt(codecTag).putInt(initialPadding).putInt(trailingPadding).putLong(bitRate).putInt(if (allowTakUnspecified) 1 else 0).put(codecData).array()
    }
    /** Unconfirmed layout and numeric output stay deferred until the actual decoder frame. */
    fun typedDecoderWire(expectedCodecId: Int): ByteArray {
        if (expectedCodecId != codecId || initialPadding != 0 || trailingPadding != 0)
            throw IOException("Typed codec does not match admitted metadata")
        return ByteBuffer.allocate(88 + codecData.size).order(ByteOrder.LITTLE_ENDIAN).put("UFG3".toByteArray())
            .putInt(codecId).putInt(sampleRate).putInt(channels).putInt(0).putInt(timeNumerator).putInt(timeDenominator)
            .putLong(duration).putInt(codecData.size).putInt(0).putInt(blockAlign).putInt(codedBits).putInt(profile)
            .putInt(codecTag).putInt(initialPadding).putInt(trailingPadding).putLong(bitRate).putInt(0)
            .putInt(1).putInt(0).put(codecData).array()
    }
    companion object {
        fun parse(wire: ByteArray, allowUnresolvedGeometry: Boolean = false): GeneralCodecDescriptor {
            if (wire.size !in 72..1024 * 1024 + 72) throw IOException("General codec descriptor size")
            val data = ByteBuffer.wrap(wire).order(ByteOrder.LITTLE_ENDIAN)
            if (data.int != 0x31474655) throw IOException("General codec descriptor version")
            val codec = data.int; val rate = data.int; val channels = data.int; val bits = data.int
            val numerator = data.int; val denominator = data.int; val duration = data.long; val extra = data.int
            val blockAlign = data.int; val codedBits = data.int; val profile = data.int; val codecTag = data.int; val initialPadding = data.int; val trailingPadding = data.int; val bitRate = data.long
            val geometryValid = if (allowUnresolvedGeometry) rate in 0..384000 && channels in 0..8 else rate in 1..384000 && channels in 1..2
            if (codec <= 0 || !geometryValid || bits !in 0..64 || numerator <= 0 || denominator <= 0 || blockAlign !in 0..8 * 1024 * 1024 || codedBits !in 0..64 || initialPadding < 0 || trailingPadding < 0 || bitRate < 0 || extra < 0 || extra != data.remaining())
                throw IOException("General codec descriptor geometry")
            return GeneralCodecDescriptor(codec, rate, channels, bits, numerator, denominator, duration, blockAlign, codedBits, profile, codecTag, initialPadding, trailingPadding, bitRate, ByteArray(extra).also(data::get))
        }
    }
}
