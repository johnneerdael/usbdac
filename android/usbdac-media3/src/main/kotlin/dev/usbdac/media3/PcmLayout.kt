package dev.usbdac.media3

import dev.usbdac.CaptureChannel
import dev.usbdac.CaptureChannelPosition as P
import dev.usbdac.StreamRequest
import java.util.Collections

/** Source-owned evidence for the order of interleaved producer lanes. */
enum class PcmLayoutEvidence { WAVE_HEADER, CAF_HEADER, DECODER_CHANNEL_LAYOUT, EAC3_PRESENTATION, TRUSTED_CALLER, USB_CONSTRAINED_RECEIPT, SUPPLIED_OUTPUT }

class PcmLayoutDescriptor(orderedChannels: List<CaptureChannel>, val evidence: PcmLayoutEvidence, val descriptorRevision: Long) {
    val orderedChannels: List<CaptureChannel> = Collections.unmodifiableList(orderedChannels.also { require(it.size in 1..(if (evidence == PcmLayoutEvidence.EAC3_PRESENTATION) 16 else 8)) }.toList())
    init {
        require(descriptorRevision >= 0 && orderedChannels.indices.all { orderedChannels[it].index == it } &&
            orderedChannels.all { it.topology == null } && orderedChannels.map { it.position }.distinct().size == orderedChannels.size)
        val positions = orderedChannels.map { it.position }.toSet()
        require(positions.all { it in if (evidence == PcmLayoutEvidence.EAC3_PRESENTATION) PcmLayouts.eac3Presentation else PcmLayouts.conventional }) { "Unsupported named PCM layout" }
    }
    override fun equals(other: Any?): Boolean = other is PcmLayoutDescriptor && orderedChannels == other.orderedChannels && evidence == other.evidence && descriptorRevision == other.descriptorRevision
    override fun hashCode(): Int = 31 * (31 * orderedChannels.hashCode() + evidence.hashCode()) + descriptorRevision.hashCode()
}

data class PcmLayoutRequest @JvmOverloads constructor(val request: StreamRequest, val layout: PcmLayoutDescriptor, val numeric: PcmNumericDescriptor? = null) {
    init {
        require(numeric == null || (numeric.channels == request.channels && numeric.sampleRate == request.sampleRate &&
            numeric.layout != null && numeric.layout.orderedChannels.map { it.position }.toSet() == layout.orderedChannels.map { it.position }.toSet() &&
            numeric.layout.descriptorRevision == layout.descriptorRevision))
        require(request.channels == layout.orderedChannels.size && layout.evidence in setOf(PcmLayoutEvidence.WAVE_HEADER, PcmLayoutEvidence.CAF_HEADER,
            PcmLayoutEvidence.DECODER_CHANNEL_LAYOUT, PcmLayoutEvidence.EAC3_PRESENTATION, PcmLayoutEvidence.TRUSTED_CALLER))
    }
}

/** Source-period evidence; a renderer Format must independently agree before use. */
@androidx.media3.common.util.UnstableApi
data class PcmSourceLayoutEvidence(val layout: PcmLayoutDescriptor, val androidMask: Int,
    val sampleRate: Int, val channels: Int, val validBits: Int)

@androidx.media3.common.util.UnstableApi
interface PcmSourceLayoutStream {
    fun pcmSourceLayout(): PcmSourceLayoutEvidence?
    fun authorizeExactPcm(): Boolean = false
}

/** WAVE and Android positional masks are distinct domains. */
object PcmLayouts {
    val front30: List<P> = Collections.unmodifiableList(listOf(P.FRONT_LEFT, P.FRONT_RIGHT, P.FRONT_CENTER))
    val back50: List<P> = Collections.unmodifiableList(listOf(P.FRONT_LEFT, P.FRONT_RIGHT, P.FRONT_CENTER, P.BACK_LEFT, P.BACK_RIGHT))
    val quad: List<P> = Collections.unmodifiableList(listOf(P.FRONT_LEFT, P.FRONT_RIGHT, P.BACK_LEFT, P.BACK_RIGHT))
    val front31: List<P> = Collections.unmodifiableList(listOf(P.FRONT_LEFT, P.FRONT_RIGHT, P.FRONT_CENTER, P.LOW_FREQUENCY))
    val back51: List<P> = Collections.unmodifiableList(listOf(P.FRONT_LEFT, P.FRONT_RIGHT, P.FRONT_CENTER, P.LOW_FREQUENCY, P.BACK_LEFT, P.BACK_RIGHT))
    val side51: List<P> = Collections.unmodifiableList(listOf(P.FRONT_LEFT, P.FRONT_RIGHT, P.FRONT_CENTER, P.LOW_FREQUENCY, P.SIDE_LEFT, P.SIDE_RIGHT))
    val surround71: List<P> = Collections.unmodifiableList(listOf(P.FRONT_LEFT, P.FRONT_RIGHT, P.FRONT_CENTER, P.LOW_FREQUENCY, P.BACK_LEFT, P.BACK_RIGHT, P.SIDE_LEFT, P.SIDE_RIGHT))
    internal val conventional = setOf(P.FRONT_LEFT, P.FRONT_RIGHT, P.FRONT_CENTER, P.LOW_FREQUENCY, P.BACK_LEFT, P.BACK_RIGHT,
        P.FRONT_LEFT_OF_CENTER, P.FRONT_RIGHT_OF_CENTER, P.BACK_CENTER, P.SIDE_LEFT, P.SIDE_RIGHT)
    internal val eac3Presentation = conventional + setOf(P.TOP_CENTER, P.TOP_FRONT_LEFT, P.TOP_FRONT_RIGHT,
        P.TOP_FRONT_CENTER, P.TOP_BACK_LEFT, P.TOP_BACK_RIGHT, P.SURROUND_DIRECT_LEFT, P.SURROUND_DIRECT_RIGHT,
        P.WIDE_LEFT, P.WIDE_RIGHT, P.LOW_FREQUENCY_2)
    private val androidPositions = listOf(
        0x0004 to P.FRONT_LEFT, 0x0008 to P.FRONT_RIGHT, 0x0010 to P.FRONT_CENTER,
        0x0020 to P.LOW_FREQUENCY, 0x0040 to P.BACK_LEFT, 0x0080 to P.BACK_RIGHT,
        0x0100 to P.FRONT_LEFT_OF_CENTER, 0x0200 to P.FRONT_RIGHT_OF_CENTER,
        0x0400 to P.BACK_CENTER, 0x0800 to P.SIDE_LEFT, 0x1000 to P.SIDE_RIGHT,
    )
    fun fromAndroidMask(mask: Int, evidence: PcmLayoutEvidence, revision: Long = 0): PcmLayoutDescriptor? {
        val positions = androidPositions.filter { mask and it.first != 0 }.map { it.second }
        val recognizedMask = androidPositions.fold(0) { result, entry -> result or entry.first }
        if (mask and recognizedMask != mask || positions.size !in 1..8) return null
        return PcmLayoutDescriptor(positions.mapIndexed { index, position -> CaptureChannel(index, position) }, evidence, revision)
    }
    fun androidMask(layout: PcmLayoutDescriptor): Int? {
        val positions = layout.orderedChannels.map { it.position }.toSet()
        if (positions.size != layout.orderedChannels.size || positions.any { it !in conventional }) return null
        return androidPositions.filter { it.second in positions }.fold(0) { mask, entry -> mask or entry.first }
    }
}
