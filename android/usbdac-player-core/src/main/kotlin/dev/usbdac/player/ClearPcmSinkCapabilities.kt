package dev.usbdac.player

import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import dev.usbdac.media3.DsdConversionSpanEvidence
import dev.usbdac.media3.DsdConversionSpanKey
import dev.usbdac.media3.DsdPcmAcceptanceListener
import dev.usbdac.media3.DsdPcmProvenanceSink
import dev.usbdac.media3.NativeAcceptedInterval
import dev.usbdac.media3.NativeDrainOutput
import dev.usbdac.media3.NativeDrainOutputSource
import dev.usbdac.media3.NativePcmBlockKey
import dev.usbdac.media3.NativePcmIntervalBlock
import dev.usbdac.media3.NativePcmIntervalSink
import dev.usbdac.media3.NativePcmKeyedSink
import dev.usbdac.media3.NativePcmNumericKind
import dev.usbdac.media3.NativePcmObservationChannel
import dev.usbdac.media3.NativePcmOccurrence
import dev.usbdac.media3.PcmFrameProgress
import dev.usbdac.media3.PcmFrameProgressSource
import dev.usbdac.media3.PcmLayoutDescriptor
import dev.usbdac.media3.PcmLayoutSink
import dev.usbdac.media3.PcmNumericDescriptor
import dev.usbdac.media3.SourcePcmPrecisionSink
import java.nio.ByteBuffer

/** Optional sink capabilities carried only while the clear PCM delegate owns the output. */
@OptIn(UnstableApi::class)
internal interface ClearPcmSinkCapabilities : PcmLayoutSink, SourcePcmPrecisionSink,
    NativePcmKeyedSink, NativeDrainOutputSource, NativePcmIntervalSink,
    PcmFrameProgressSource, DsdPcmProvenanceSink {

    /** Null whenever the protected or Android leg owns the sink. */
    val clearPcmCapabilityTarget: AudioSink?

    override fun supportsPcmLayout(format: Format, layout: PcmLayoutDescriptor): Boolean =
        (clearPcmCapabilityTarget as? PcmLayoutSink)?.supportsPcmLayout(format, layout) == true

    override fun configurePcmLayout(config: AudioSink.AudioSinkConfig, layout: PcmLayoutDescriptor) {
        val target = clearPcmCapabilityTarget as? PcmLayoutSink
            ?: throw AudioSink.ConfigurationException("Clear PCM layout unavailable", config.format)
        target.configurePcmLayout(config, layout)
    }

    override fun supportsSourcePcmPrecision(format: Format, layout: PcmLayoutDescriptor,
        kind: NativePcmNumericKind, validBits: Int?): Boolean =
        (clearPcmCapabilityTarget as? SourcePcmPrecisionSink)?.supportsSourcePcmPrecision(format, layout, kind, validBits)
            ?: supportsPcmLayout(format, layout)

    override fun configureSourcePcmPrecision(evidence: PcmNumericDescriptor) {
        checkNotNull(clearPcmCapabilityTarget as? SourcePcmPrecisionSink) { "Clear PCM precision unavailable" }
            .configureSourcePcmPrecision(evidence)
    }

    override fun clearSourcePcmPrecision() {
        (clearPcmCapabilityTarget as? SourcePcmPrecisionSink)?.clearSourcePcmPrecision()
    }

    override fun beginSourcePcmBlock(occurrence: NativePcmOccurrence, buffer: ByteBuffer) {
        checkNotNull(clearPcmCapabilityTarget as? SourcePcmPrecisionSink) { "Clear PCM precision unavailable" }
            .beginSourcePcmBlock(occurrence, buffer)
    }

    override fun finishSourcePcmBlock(buffer: ByteBuffer) {
        checkNotNull(clearPcmCapabilityTarget as? SourcePcmPrecisionSink) { "Clear PCM precision unavailable" }
            .finishSourcePcmBlock(buffer)
    }

    override fun supportsNativePcmKeys(): Boolean =
        (clearPcmCapabilityTarget as? NativePcmKeyedSink)?.supportsNativePcmKeys() == true

    override fun beginNativePcmBlock(key: NativePcmBlockKey, channel: NativePcmObservationChannel, buffer: ByteBuffer): Boolean =
        (clearPcmCapabilityTarget as? NativePcmKeyedSink)?.beginNativePcmBlock(key, channel, buffer) == true

    override fun nativeDrainOutput(): NativeDrainOutput? =
        (clearPcmCapabilityTarget as? NativeDrainOutputSource)?.nativeDrainOutput()

    override fun beginNativeInterval(block: NativePcmIntervalBlock, buffer: ByteBuffer) {
        (clearPcmCapabilityTarget as? NativePcmIntervalSink)?.beginNativeInterval(block, buffer)
    }

    override fun finishNativeIntervalBlock(buffer: ByteBuffer) {
        (clearPcmCapabilityTarget as? NativePcmIntervalSink)?.finishNativeIntervalBlock(buffer)
    }

    override fun sealNativeInterval(occurrence: NativePcmOccurrence) {
        (clearPcmCapabilityTarget as? NativePcmIntervalSink)?.sealNativeInterval(occurrence)
    }

    override fun acceptedNativeInterval(occurrence: NativePcmOccurrence): NativeAcceptedInterval? =
        (clearPcmCapabilityTarget as? NativePcmIntervalSink)?.acceptedNativeInterval(occurrence)

    override fun pcmFrameProgress(): PcmFrameProgress? =
        (clearPcmCapabilityTarget as? PcmFrameProgressSource)?.pcmFrameProgress()

    override fun beginDsdPcmBlock(evidence: DsdConversionSpanEvidence, buffer: ByteBuffer, firstPcmFrame: Long,
        frameCount: Int, listener: DsdPcmAcceptanceListener): Boolean =
        (clearPcmCapabilityTarget as? DsdPcmProvenanceSink)
            ?.beginDsdPcmBlock(evidence, buffer, firstPcmFrame, frameCount, listener) == true

    override fun endDsdPcmBlock(key: DsdConversionSpanKey, discardedFrames: Int) {
        (clearPcmCapabilityTarget as? DsdPcmProvenanceSink)?.endDsdPcmBlock(key, discardedFrames)
    }

    override fun abandonDsdPcmBlock(key: DsdConversionSpanKey) {
        (clearPcmCapabilityTarget as? DsdPcmProvenanceSink)?.abandonDsdPcmBlock(key)
    }
}
