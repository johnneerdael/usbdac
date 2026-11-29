package dev.usbdac.formats.essential

import dev.usbdac.CaptureChannel
import dev.usbdac.CaptureChannelPosition
import dev.usbdac.media3.NativePcmNumericKind
import dev.usbdac.media3.PcmLayoutDescriptor
import dev.usbdac.media3.PcmLayoutEvidence
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Owned PCM and the exact decoded lane order for one FFmpeg frame. */
internal data class NativeTypedFrame(
    val pts: Long,
    val timeNumerator: Int,
    val timeDenominator: Int,
    val sampleRate: Int,
    val frameCount: Int,
    val numericKind: NativePcmNumericKind,
    val sourceValidBits: Int?,
    val layout: PcmLayoutDescriptor,
    val discard: Boolean,
    val startSkip: Long?,
    val endDiscard: Long?,
    val startSkipReason: Int?,
    val endDiscardReason: Int?,
    val bytes: ByteArray,
)

internal fun parseNativeTypedFrames(wire: ByteArray): List<NativeTypedFrame> {
    if (wire.size !in 8..4 * 1024 * 1024) throw IOException("Typed decoded envelope size")
    val data = ByteBuffer.wrap(wire).order(ByteOrder.LITTLE_ENDIAN)
    val version = data.int
    if (version != 0x34424655 && version != 0x35424655) throw IOException("Typed decoded envelope version")
    val roleSlots = if (version == 0x35424655) 16 else 8
    val count = data.int
    if (count !in 0..64) throw IOException("Typed decoded frame count")
    val roles = listOf(
        CaptureChannelPosition.FRONT_LEFT, CaptureChannelPosition.FRONT_RIGHT,
        CaptureChannelPosition.FRONT_CENTER, CaptureChannelPosition.LOW_FREQUENCY,
        CaptureChannelPosition.BACK_LEFT, CaptureChannelPosition.BACK_RIGHT,
        CaptureChannelPosition.FRONT_LEFT_OF_CENTER, CaptureChannelPosition.FRONT_RIGHT_OF_CENTER,
        CaptureChannelPosition.BACK_CENTER, CaptureChannelPosition.SIDE_LEFT, CaptureChannelPosition.SIDE_RIGHT,
        CaptureChannelPosition.TOP_CENTER, CaptureChannelPosition.TOP_FRONT_LEFT, CaptureChannelPosition.TOP_FRONT_RIGHT,
        CaptureChannelPosition.TOP_FRONT_CENTER, CaptureChannelPosition.TOP_BACK_LEFT, CaptureChannelPosition.TOP_BACK_RIGHT,
        CaptureChannelPosition.SURROUND_DIRECT_LEFT, CaptureChannelPosition.SURROUND_DIRECT_RIGHT,
        CaptureChannelPosition.WIDE_LEFT, CaptureChannelPosition.WIDE_RIGHT, CaptureChannelPosition.LOW_FREQUENCY_2,
    )
    val frames = ArrayList<NativeTypedFrame>(count)
    repeat(count) {
        if (data.remaining() < 64 + roleSlots * 4) throw IOException("Typed decoded frame header")
        val pts = data.long
        val numerator = data.int
        val denominator = data.int
        val rate = data.int
        val samples = data.int
        val kind = when (data.int) {
            1 -> NativePcmNumericKind.SIGNED_MSB_INT32
            2 -> NativePcmNumericKind.IEEE_FLOAT32
            else -> throw IOException("Typed decoded numeric kind")
        }
        val validBits = data.int.let { if (it == 0) null else it }
        val channels = data.int
        val revision = data.long
        val size = data.int
        val fidelity = data.int
        val ids = IntArray(roleSlots) { data.int }
        val startSkip = data.int.toLong() and 0xffffffffL
        val endDiscard = data.int.toLong() and 0xffffffffL
        val trimFlags = data.int
        if (numerator <= 0 || denominator <= 0 || rate !in 1..384000 || samples <= 0 || channels !in 1..roleSlots ||
            revision <= 0 || size < 0 || size.toLong() != samples.toLong() * channels * 4 || size > data.remaining() ||
            fidelity !in 0..1 || trimFlags and 0xfffe0000.toInt() != 0 ||
            (trimFlags and 0x10000 == 0 && (trimFlags != 0 || startSkip != 0L || endDiscard != 0L)) ||
            (kind == NativePcmNumericKind.IEEE_FLOAT32 && validBits != null) ||
            (validBits != null && validBits !in 1..32) || ids.drop(channels).any { it != 0 })
            throw IOException("Typed decoded geometry")
        val positions = ids.take(channels).map { id -> roles.getOrNull(id - 1) ?: throw IOException("Unknown decoded channel") }
        if (positions.distinct().size != positions.size) throw IOException("Duplicate decoded channel")
        val payload = ByteArray(size).also(data::get)
        if (kind == NativePcmNumericKind.IEEE_FLOAT32) {
            val values = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
            while (values.hasRemaining()) if (values.int and 0x7f800000 == 0x7f800000) throw IOException("Nonfinite decoded float")
        }
        val layout = PcmLayoutDescriptor(positions.mapIndexed { index, role -> CaptureChannel(index, role) },
            if (roleSlots == 16) PcmLayoutEvidence.EAC3_PRESENTATION else PcmLayoutEvidence.DECODER_CHANNEL_LAYOUT, revision)
        val hasTrim = trimFlags and 0x10000 != 0
        frames += NativeTypedFrame(pts, numerator, denominator, rate, samples, kind, validBits, layout, fidelity == 1,
            startSkip.takeIf { hasTrim }, endDiscard.takeIf { hasTrim },
            (trimFlags and 0xff).takeIf { hasTrim }, ((trimFlags ushr 8) and 0xff).takeIf { hasTrim }, payload)
    }
    if (data.hasRemaining()) throw IOException("Typed decoded envelope tail")
    return frames
}
