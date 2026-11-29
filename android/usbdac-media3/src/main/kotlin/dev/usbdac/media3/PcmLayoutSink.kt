package dev.usbdac.media3

import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink

@UnstableApi
interface PcmLayoutSink {
    fun supportsPcmLayout(format: Format, layout: PcmLayoutDescriptor): Boolean
    fun configurePcmLayout(config: AudioSink.AudioSinkConfig, layout: PcmLayoutDescriptor)
}

@UnstableApi
class PcmLayoutReport @JvmOverloads constructor(val source: PcmLayoutDescriptor, val producer: PcmLayoutDescriptor, val wire: PcmLayoutDescriptor, wireToInput: List<Int>,
    /** In-process identity of the output lease that accepted this layout; never an open authority. */
    val outputIdentity: dev.usbdac.PcmOutput? = null,
    val producerNumeric: PcmNumericDescriptor? = null,
    val sourceFrameBytes: Int? = null,
    val writeFrameBytes: Int? = null,
    val wireFrameBytes: Int? = null,
    val wireSampleRate: Int? = null,
    val wireValidBits: Int? = null,
    val wireEncoding: dev.usbdac.StreamEncoding? = null,
    val conversion: dev.usbdac.ConversionPlan? = null,
    val selection: dev.usbdac.SelectedPcmLayout? = null,
    wireToProducer: List<Int>? = null) {
    /** Producer lane i came from this decoded source lane, before the sink's wire permutation. */
    val producerToSource: List<Int> = java.util.Collections.unmodifiableList(producer.orderedChannels.map { lane ->
        source.orderedChannels.indexOfFirst { it.position == lane.position }.also { require(it >= 0) }
    })
    /** Wire lane i receives sink input lane wireToInput[i]. */
    val wireToInput: List<Int> = java.util.Collections.unmodifiableList(wireToInput.also {
        require(it.size == source.orderedChannels.size && it.toSet() == source.orderedChannels.indices.toSet() &&
            producer.orderedChannels.size == it.size && wire.orderedChannels.size == it.size)
    }.toList())
    /** Wire lane i receives the named producer lane at this index. */
    val wireToProducer: List<Int> = java.util.Collections.unmodifiableList((wireToProducer ?: this.wireToInput).also {
        require(it.size == producer.orderedChannels.size && it.toSet() == producer.orderedChannels.indices.toSet())
    }.toList())
    /** Wire lane i receives the decoded source lane at this index. */
    val wireToSource: List<Int> = java.util.Collections.unmodifiableList(this.wireToProducer.map { producerToSource[it] })
    override fun equals(other: Any?): Boolean = other is PcmLayoutReport && source == other.source && producer == other.producer && wire == other.wire && wireToInput == other.wireToInput && outputIdentity === other.outputIdentity && producerNumeric == other.producerNumeric && sourceFrameBytes == other.sourceFrameBytes &&
        writeFrameBytes == other.writeFrameBytes && wireFrameBytes == other.wireFrameBytes && wireSampleRate == other.wireSampleRate &&
        wireValidBits == other.wireValidBits && wireEncoding == other.wireEncoding && conversion == other.conversion && selection === other.selection && wireToProducer == other.wireToProducer
    override fun hashCode(): Int = 31 * (31 * (31 * source.hashCode() + producer.hashCode()) + wire.hashCode()) + wireToInput.hashCode() + System.identityHashCode(outputIdentity) + (producerNumeric?.hashCode() ?: 0) + (sourceFrameBytes ?: 0) + (writeFrameBytes ?: 0) +
        (wireFrameBytes ?: 0) + (wireSampleRate ?: 0) + (wireValidBits ?: 0) + (wireEncoding?.hashCode() ?: 0) + (conversion?.hashCode() ?: 0) + System.identityHashCode(selection) + wireToProducer.hashCode()
}

/** Counters have separate units; wire frames are null when no native stream exposes them. */
@UnstableApi
data class PcmFrameProgress(val sourceAcceptedFrames: Long, val wireAcceptedFrames: Long?,
    val sourceSampleRate: Int, val wireSampleRate: Int?, val sourcePlayedFrames: Long?, val wirePlayedFrames: Long?)

@UnstableApi
interface PcmFrameProgressSource {
    /** Sample on the sink playback thread; callers on other threads must marshal there. */
    fun pcmFrameProgress(): PcmFrameProgress?
}

@UnstableApi
interface PcmLayoutReportSource { fun pcmLayoutReport(): PcmLayoutReport? }

@UnstableApi
data class NativePcmLayoutSnapshot(val occurrence: NativePcmOccurrence, val layout: PcmLayoutDescriptor)

@UnstableApi
interface NativePcmLayoutSource { fun nativePcmLayout(): NativePcmLayoutSnapshot? }
