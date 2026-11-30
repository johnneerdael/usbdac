package dev.usbdac.formats.essential

import java.io.Closeable

/** A single clear ISO-BMFF sample, held on its original source owner. */
internal data class UsacAccessUnit(
    val bytes: ByteArray,
    val pts: Long,
    val dts: Long,
    val duration: Long,
    val timeScale: Int,
    val configurationRevision: Long,
    val decoderPreroll: Boolean,
    /** Counts in decoded output frames, after the decoder's own preroll. */
    val trimStartFrames: Long,
    val trimEndFrames: Long,
)

/** Implemented by the existing ISO-BMFF owner after clear AOT 42 admission. */
internal interface UsacAccessUnitSource : Closeable {
    val audioSpecificConfig: ByteArray
    fun nextAccessUnit(): UsacAccessUnit?
    fun rewind()
    fun cancel()
}
