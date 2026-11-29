package dev.usbdac.player

import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.SampleStream

/** Ownership receipt for a finite clear prefix, independent of source EOS. */
@UnstableApi
data class ClearLegBoundaryReceipt(
    val stream: SampleStream,
    val marker: Any,
    val acceptedAccessUnits: Long,
    val acceptedCarrierBytes: Long,
)

@UnstableApi
sealed interface ClearLegBoundaryProgress {
    data object Waiting : ClearLegBoundaryProgress
    data class Submitted(val receipt: ClearLegBoundaryReceipt) : ClearLegBoundaryProgress
    data class Drained(val receipt: ClearLegBoundaryReceipt) : ClearLegBoundaryProgress
    data class Unavailable(val reason: String) : ClearLegBoundaryProgress
}

/**
 * Freezes further upstream reads while completing already-owned clear work.
 * A drained receipt does not retire the renderer, sink or physical output.
 */
@UnstableApi
interface ClearLegBoundaryFinalizer {
    fun requestClearBoundary(expectedStream: SampleStream, marker: Any): Boolean
    fun setBoundaryPlayIntent(marker: Any, shouldPlay: Boolean)
    fun advanceClearBoundary(marker: Any): ClearLegBoundaryProgress
}

/** Exact accounting for one direct coded bypass. Mutated on the playback thread. */
@UnstableApi
class ConfiguredClearPrefix(private val stream: SampleStream) {
    private var read = 0L
    private var submitted = 0L
    private var expectedBytes = 0L
    private var bytes = 0L
    private var marker: Any? = null
    private var uncertain = false
    fun readAccessUnit(size: Int) {
        if (marker != null || size <= 0 || read == Long.MAX_VALUE) { uncertain = true; return }
        try { read++; expectedBytes = Math.addExact(expectedBytes, size.toLong()) }
        catch (_: ArithmeticException) { uncertain = true }
    }
    fun uncertain() { uncertain = true }
    fun accepted(count: Int, byteCount: Long) {
        if (count <= 0 || byteCount <= 0) { uncertain = true; return }
        try { submitted = Math.addExact(submitted, count.toLong()); bytes = Math.addExact(bytes, byteCount) }
        catch (_: ArithmeticException) { uncertain = true }
    }
    fun request(expected: SampleStream, boundary: Any): Boolean {
        if (expected !== stream || marker != null && marker !== boundary) return false
        marker = boundary
        return true
    }
    fun receipt(boundary: Any): ClearLegBoundaryProgress {
        if (marker !== boundary || uncertain || submitted > read) return ClearLegBoundaryProgress.Unavailable("clear_prefix_accounting_uncertain")
        if (submitted < read) return ClearLegBoundaryProgress.Waiting
        if (bytes != expectedBytes) return ClearLegBoundaryProgress.Unavailable("clear_prefix_bytes_mismatch")
        return ClearLegBoundaryProgress.Submitted(ClearLegBoundaryReceipt(stream, boundary, submitted, bytes))
    }
}

@UnstableApi
interface ConfiguredClearPrefixSink {
    fun requestConfiguredBoundary(stream: SampleStream, marker: Any): Boolean
    fun configuredBoundaryProgress(marker: Any, shouldPlay: Boolean): ClearLegBoundaryProgress
    fun configuredOutputUncertain()
}
