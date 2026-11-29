package dev.usbdac.media3

import androidx.media3.common.util.UnstableApi
import dev.usbdac.PcmLayout
import java.nio.ByteBuffer

/** Integer alignment within the producer's storage word. */
enum class PcmIntegerAlignment { MSB_ALIGNED }

/**
 * Evidence for the actual normalized producer samples of one admitted occurrence.
 * Float precision is deliberately not expressed as an integer valid-bit count.
 */
@UnstableApi
data class PcmNumericDescriptor(
    val occurrence: NativePcmOccurrence,
    val kind: NativePcmNumericKind,
    val storageBytes: Int,
    val validBits: Int?,
    val alignment: PcmIntegerAlignment?,
    val sampleRate: Int,
    val channels: Int,
    val layout: PcmLayoutDescriptor?,
    val decodedLayout: PcmLayoutDescriptor? = null,
) {
    init {
        require(storageBytes == 4 && sampleRate in 1..384000 && channels in 1..(if (layout?.evidence == PcmLayoutEvidence.EAC3_PRESENTATION) 16 else 8))
        require(layout != null || channels <= 2)
        require(layout == null || layout.orderedChannels.size == channels)
        require(decodedLayout == null || (layout != null && decodedLayout.orderedChannels.size == channels &&
            decodedLayout.descriptorRevision == occurrence.descriptorRevision &&
            decodedLayout.orderedChannels.map { it.position }.toSet() == layout.orderedChannels.map { it.position }.toSet()))
        require(occurrence.seekGeneration >= 0 && (layout == null || occurrence.descriptorRevision == layout.descriptorRevision))
        require(!occurrence.trackId.isNullOrBlank())
        require(layout == null || layout.evidence in setOf(PcmLayoutEvidence.WAVE_HEADER, PcmLayoutEvidence.CAF_HEADER, PcmLayoutEvidence.DECODER_CHANNEL_LAYOUT, PcmLayoutEvidence.EAC3_PRESENTATION, PcmLayoutEvidence.TRUSTED_CALLER))
        when (kind) {
            NativePcmNumericKind.SIGNED_MSB_INT32 -> require((validBits == null || validBits in 1..32) && alignment == PcmIntegerAlignment.MSB_ALIGNED)
            NativePcmNumericKind.IEEE_FLOAT32 -> require(validBits == null && alignment == null && (layout == null || layout.evidence in setOf(PcmLayoutEvidence.DECODER_CHANNEL_LAYOUT, PcmLayoutEvidence.EAC3_PRESENTATION, PcmLayoutEvidence.CAF_HEADER)))
        }
    }

    /** Existing SDK converter input layout; it is a containing width, not source precision. */
    val sdkSourceLayout: PcmLayout get() = when (kind) {
        NativePcmNumericKind.IEEE_FLOAT32 -> PcmLayout.FLOAT_32
        NativePcmNumericKind.SIGNED_MSB_INT32 -> when (validBits ?: 32) {
            in 1..16 -> PcmLayout.PCM_16_IN_32
            in 17..24 -> PcmLayout.PCM_24_IN_32
            else -> PcmLayout.PCM_32
        }
    }
    val containingBits: Int get() = when (sdkSourceLayout) {
        PcmLayout.PCM_16_IN_32 -> 16
        PcmLayout.PCM_24_IN_32 -> 24
        else -> 32
    }
}

/** A contradiction in producer geometry or integer padding; never recover by changing destination. */
class PcmNumericContractException(message: String) : IllegalArgumentException(message)

/** Validate the entire block without consuming it, before submitting any bytes of that block. */
@UnstableApi
fun validatePcmNumericBlock(descriptor: PcmNumericDescriptor, block: ByteBuffer, frames: Int) {
    val frameBytes = descriptor.storageBytes.toLong() * descriptor.channels
    if (frames <= 0 || block.remaining().toLong() != frameBytes * frames.toLong())
        throw PcmNumericContractException("PCM block geometry contradicts its descriptor")
    if (descriptor.kind != NativePcmNumericKind.SIGNED_MSB_INT32) return
    val paddingBits = 32 - (descriptor.validBits ?: 32)
    if (paddingBits == 0) return
    val fullBytes = paddingBits / 8
    val partialMask = (1 shl (paddingBits % 8)) - 1
    var offset = block.position()
    while (offset < block.limit()) {
        for (i in 0 until fullBytes) {
            if ((block.get(offset + i).toInt() and 0xff) != 0)
                throw PcmNumericContractException("PCM integer padding contradicts declared valid bits")
        }
        if (partialMask != 0 && (block.get(offset + fullBytes).toInt() and partialMask) != 0)
            throw PcmNumericContractException("PCM integer padding contradicts declared valid bits")
        offset += 4
    }
}

/** Optional handoff; a wrapper must forward or reject this capability, never silently drop it. */
@UnstableApi
interface SourcePcmPrecisionSink {
    /** A prospective shape check; this does not authorize an output or attest block contents. */
    fun supportsSourcePcmPrecision(format: androidx.media3.common.Format, layout: PcmLayoutDescriptor,
        kind: NativePcmNumericKind, validBits: Int?): Boolean
    fun configureSourcePcmPrecision(evidence: PcmNumericDescriptor)
    fun clearSourcePcmPrecision()
    fun beginSourcePcmBlock(occurrence: NativePcmOccurrence, buffer: ByteBuffer)
    fun finishSourcePcmBlock(buffer: ByteBuffer)
}
