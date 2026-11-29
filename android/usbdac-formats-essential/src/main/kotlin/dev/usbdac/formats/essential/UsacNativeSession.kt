package dev.usbdac.formats.essential

import dev.usbdac.player.PlaybackRetirementRegistry
import dev.usbdac.player.PlaybackRetirementTicket
import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Single-owner native decoder. Container timing and trim remain with the source. */
internal class UsacNativeSession private constructor(
    private var handle: Long,
    private val ticket: PlaybackRetirementTicket?,
) : Closeable {
    data class Processing(val enabled: Boolean, val effect: Int = 0, val targetLoudness: Int = -24,
                          val normalization: Boolean = false, val config: ByteArray? = null, val loudness: ByteArray? = null)
    data class DrcStatus(val effect: Int, val targetLoudness: Int, val normalization: Boolean,
                         val selected: List<Int>, val downmix: List<Int>, val boost: Float, val compress: Float, val loudnessGain: Float) {
        fun identity(): String = "drc:e=$effect:t=$targetLoudness:n=${if (normalization) 1 else 0}:s=${selected.joinToString(",")}:d=${downmix.joinToString(",")}:b=${java.lang.Float.toHexString(boost)}:c=${java.lang.Float.toHexString(compress)}"
    }
    data class Result(
        val consumedBytes: Int,
        val sampleRate: Int,
        val channels: Int,
        val frameCount: Int,
        val prerollSlices: Int,
        val prerollFrames: Int,
        val initialized: Boolean,
        val finished: Boolean,
        val needsInput: Boolean,
        val drc: DrcStatus?,
        val pcm: ByteArray,
    )

    @Synchronized fun feed(input: ByteArray?, inputOver: Boolean = false): Result {
        val value = handle.takeIf { it != 0L } ?: throw IOException("USAC decoder closed")
        val wire = nativeFeed(value, input, inputOver)
        if (wire.size < 92) throw IOException("USAC output header truncated")
        val data = ByteBuffer.wrap(wire).order(ByteOrder.LITTLE_ENDIAN)
        if (data.int != 0x32435355) throw IOException("USAC output version")
        val status = data.int
        val consumed = data.int
        val rate = data.int
        val channels = data.int
        val frames = data.int
        val prerollSlices = data.int
        val prerollFrames = data.int
        val initialized = data.int
        val applied = data.int
        val effect = data.int; val target = data.int; val normalization = data.int; val selectedCount = data.int
        val selected = List(3) { data.int }; val downmix = List(3) { data.int }
        val boost = data.float; val compress = data.float; val loudness = data.float
        if (status !in 0..2 || initialized !in 0..1 || consumed !in 0..(input?.size ?: 0) || frames < 0 || prerollSlices !in 0..32 || prerollFrames < 0 ||
            applied !in 0..1 || normalization !in 0..1 || selectedCount !in 0..3 || !boost.isFinite() || !compress.isFinite() || !loudness.isFinite() ||
            (applied == 1 && (selectedCount == 0 || frames == 0)) ||
            (frames > 0 && (rate !in 1..384000 || channels !in 1..2)) ||
            (frames.toLong() * channels * 4 != data.remaining().toLong())) throw IOException("Invalid USAC output")
        val pcm = ByteArray(data.remaining()).also(data::get)
        val drc = if (applied == 1) DrcStatus(effect, target, normalization == 1, selected.take(selectedCount),
            downmix.take(selectedCount), boost, compress, loudness) else null
        return Result(consumed, rate, channels, frames, prerollSlices, prerollFrames, initialized == 1, status == 2, status == 1, drc, pcm)
    }

    @Synchronized fun inputCapacity(): Int {
        val value = handle.takeIf { it != 0L } ?: throw IOException("USAC decoder closed")
        return nativeInputCapacity(value).takeIf { it in 1..(16 * 1024 * 1024) }
            ?: throw IOException("Invalid USAC decoder input capacity")
    }

    fun buildIdentity(): String = nativeBuildIdentity().takeIf { it.matches(Regex("[0-9a-f]{64}")) }
        ?: throw IOException("Invalid USAC build identity")

    @Synchronized override fun close() {
        val value = handle
        if (value == 0L) return
        handle = 0
        ticket?.releaseRequested()
        try { nativeClose(value); ticket?.quiescent() }
        catch (failure: Throwable) { ticket?.failed("USAC decoder close failed"); throw failure }
    }

    companion object {
        init { System.loadLibrary("usbdac_usac") }
        @JvmStatic private external fun nativeOpen(drc: Boolean, effect: Int, targetLoudness: Int, normalization: Int,
                                                  config: ByteArray?, loudness: ByteArray?): Long
        @JvmStatic private external fun nativeInputCapacity(handle: Long): Int
        @JvmStatic private external fun nativeBuildIdentity(): String
        @JvmStatic private external fun nativeFeed(handle: Long, input: ByteArray?, inputOver: Boolean): ByteArray
        @JvmStatic private external fun nativeClose(handle: Long)

        fun open(registry: PlaybackRetirementRegistry?, processing: Processing = Processing(false)): UsacNativeSession {
            val ticket = registry?.register("USAC_DECODER_CONTEXT")
            val handle = try { nativeOpen(processing.enabled, processing.effect, processing.targetLoudness, if (processing.normalization) 1 else 0,
                processing.config, processing.loudness) } catch (failure: Throwable) {
                ticket?.unknown("USAC initialization disposition unavailable")
                throw failure
            }
            if (handle == 0L) { ticket?.unknown("USAC initialization disposition unavailable"); throw IOException("USAC decoder unavailable") }
            return try { UsacNativeSession(handle, ticket) } catch (failure: Throwable) {
                ticket?.releaseRequested()
                try { nativeClose(handle); ticket?.quiescent() } catch (cleanup: Throwable) {
                    ticket?.failed("USAC construction cleanup failed")
                    failure.addSuppressed(cleanup)
                }
                throw failure
            }
        }
    }
}
