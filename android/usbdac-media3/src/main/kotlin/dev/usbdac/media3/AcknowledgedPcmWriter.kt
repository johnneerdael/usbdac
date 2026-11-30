package dev.usbdac.media3

import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import dev.usbdac.DacException
import dev.usbdac.OutputKind
import dev.usbdac.StreamEncoding
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** A failed direct write, with the disposition of its attempted wire frames. */
@UnstableApi
class AcknowledgedPcmWriteException(
    message: String,
    val acceptanceCertain: Boolean,
    cause: Throwable? = null,
) : IOException(message, cause)

/**
 * Sends decoded PCM to one already-negotiated direct USB stream.
 *
 * The caller supplies the proven mapping from each wire lane to its source
 * lane. This writer owns only a bounded scratch buffer. The caller retains the
 * input buffer and owns stream playback, drain, close and USB handback.
 */
@UnstableApi
class AcknowledgedPcmWriter(
    private val opened: OpenedOutput,
    sourceEncoding: Int,
    sourceRate: Int,
    private val channels: Int,
    wireToInput: IntArray,
    allowFloatTo24: Boolean,
) {
    private val floatInput = sourceEncoding == C.ENCODING_PCM_FLOAT
    private val sourceBytes = when (sourceEncoding) {
        C.ENCODING_PCM_16BIT -> 2
        C.ENCODING_PCM_24BIT -> 3
        C.ENCODING_PCM_32BIT, C.ENCODING_PCM_FLOAT -> 4
        else -> throw IllegalArgumentException("Unsupported decoded PCM encoding")
    }
    private val inputFrameBytes = Math.multiplyExact(channels, sourceBytes)
    private val format = opened.format
    private val wireFrameBytes = format.bytesPerFrame
    private val permutation = wireToInput.copyOf()
    private val stage = ByteBuffer.allocateDirect(STAGING_BYTES).order(ByteOrder.LITTLE_ENDIAN)

    /** The decoded producer representation, independent of the encoded source. */
    val producerEncoding: Int = sourceEncoding
    val producerContainerBits: Int = sourceBytes * 8
    val conversionDescription: String = if (floatInput) "Float32 quantized to signed PCM24" else "Integer PCM packed or widened"
    /** Saturated float samples among frames actually acknowledged by the DAC. */
    var clippedSamples: Long = 0
        private set
    /** Source frames deliberately silenced after physical acknowledgment. */
    var mutedFrames: Long = 0
        private set

    init {
        require(channels in 1..8 && sourceRate > 0)
        val selected = requireNotNull(opened.selected) { "SDK direct output required" }
        val physical = requireNotNull(selected.stream) { "USB DAC stream required" }.format
        require(opened.output === selected && selected.decision.kind == OutputKind.DIRECT_USB &&
            selected.decision.conversion == null && selected.decision.processing == null &&
            selected.format == format && physical.encoding == format.encoding && physical.sampleRate == format.sampleRate &&
            physical.counterRateHz == format.counterRateHz && physical.channels == format.channels &&
            physical.validBits == format.validBits && physical.subslotBytes == format.subslotBytes &&
            !physical.rateDiffersFromRequest) { "Unconverted USB output receipt required" }
        require(format.encoding == StreamEncoding.PCM && format.sampleRate == sourceRate &&
            format.counterRateHz == sourceRate && format.channels == channels)
        require(format.validBits in setOf(16, 24, 32) && format.subslotBytes in 2..4 &&
            format.validBits <= format.subslotBytes * 8 && wireFrameBytes == format.subslotBytes * channels)
        require(permutation.size == channels && permutation.toSet() == (0 until channels).toSet())
        if (floatInput) {
            require(allowFloatTo24 && format.validBits == 24) { "Float PCM requires explicit 24-bit conversion" }
        } else {
            require(format.validBits >= sourceBytes * 8) { "Integer PCM narrowing is not supported" }
        }
    }

    /** No input bytes are owned after a call returns. */
    val hasPendingBytes: Boolean get() = false

    /**
     * Attempt one bounded write and return the number of acknowledged source
     * frames. The input position advances exactly once for those frames.
     */
    fun write(input: ByteBuffer): Int = write(input, muted = false)

    /** Silence a block without changing its frame count or acknowledgment semantics. */
    fun write(input: ByteBuffer, muted: Boolean): Int {
        require(input.remaining() % inputFrameBytes == 0) { "Incomplete decoded PCM frame" }
        if (!input.hasRemaining()) return 0
        val frameCount = minOf(input.remaining() / inputFrameBytes, stage.capacity() / wireFrameBytes)
        val start = input.position()
        val clippedPerFrame = if (floatInput) IntArray(frameCount) else null
        stage.clear()
        for (frame in 0 until frameCount) {
            for (lane in permutation) {
                val offset = start + frame * inputFrameBytes + lane * sourceBytes
                if (muted) {
                    repeat(format.subslotBytes) { stage.put(0) }
                } else if (floatInput) {
                    val bits = readLittleEndian(input, offset, 4)
                    val value = Float.fromBits(bits)
                    require(value.isFinite()) { "Non-finite decoded float PCM" }
                    // MediaCodec float PCM is normalized to [-1, 1]. Values
                    // outside that interval saturate at the signed 24-bit range.
                    val sample = Math.round(value.toDouble() * 8_388_608.0)
                        .coerceIn(-8_388_608L, 8_388_607L).toInt()
                    if (value < -1f || value > (8_388_607.0 / 8_388_608.0).toFloat()) {
                        checkNotNull(clippedPerFrame)[frame]++
                    }
                    writeSample(sample, 3)
                } else {
                    writeSample(readLittleEndian(input, offset, sourceBytes), sourceBytes)
                }
            }
        }
        stage.flip()
        val offered = stage.remaining()
        val accepted = try {
            opened.output.write(stage)
        } catch (failure: DacException) {
            throw AcknowledgedPcmWriteException("Direct USB PCM write failed", stage.position() == 0, failure)
        } catch (failure: Exception) {
            throw AcknowledgedPcmWriteException("Direct USB PCM acceptance is uncertain", false, failure)
        }
        if (accepted < 0 || accepted > offered || accepted % wireFrameBytes != 0 || stage.position() != accepted) {
            throw AcknowledgedPcmWriteException("Direct USB PCM acknowledgment is inconsistent", false)
        }
        val frames = accepted / wireFrameBytes
        input.position(start + frames * inputFrameBytes)
        if (muted) mutedFrames = if (mutedFrames > Long.MAX_VALUE - frames) Long.MAX_VALUE else mutedFrames + frames
        if (clippedPerFrame != null) {
            for (frame in 0 until frames) {
                val clipped = clippedPerFrame[frame].toLong()
                clippedSamples = if (clippedSamples > Long.MAX_VALUE - clipped) Long.MAX_VALUE else clippedSamples + clipped
            }
        }
        return frames
    }

    private fun readLittleEndian(input: ByteBuffer, offset: Int, bytes: Int): Int {
        var value = 0
        repeat(bytes) { index -> value = value or ((input.get(offset + index).toInt() and 0xff) shl (index * 8)) }
        return value
    }

    /** Pad least-significant bytes for the driver's left-justified USB slots. */
    private fun writeSample(value: Int, bytes: Int) {
        repeat(format.subslotBytes - bytes) { stage.put(0) }
        repeat(bytes) { index -> stage.put((value ushr (index * 8)).toByte()) }
    }

    companion object {
        private const val STAGING_BYTES = 65536
    }
}
