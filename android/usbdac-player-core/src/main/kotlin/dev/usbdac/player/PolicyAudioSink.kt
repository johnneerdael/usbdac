package dev.usbdac.player

import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioOffloadSupport
import androidx.media3.exoplayer.audio.AudioOutputProvider
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink

/** Fixed output mode for the lifetime of this sink; never advertises compressed bypass. */
@OptIn(UnstableApi::class)
internal open class PolicyAudioSink(private val delegate: AudioSink, private val androidOutput: Boolean,
    private val unavailableVolume: (() -> Unit)? = null, private val sourceLayouts: PcmSourceLayoutRegistry? = null,
    private val onLayout: ((dev.usbdac.media3.PcmLayoutReport?) -> Unit)? = null,
    private val onAudioTrackInitialized: ((AudioSink.AudioTrackConfig) -> Unit)? = null,
    private val onConfigure: (Format) -> Unit,
    private val configuredFacts: ((Long, Long) -> ConfiguredSignalPhysicalFacts?)? = null,
    private val stockEncodedGuard: ConfiguredStockEncodedGuard? = null) : ForwardingAudioSink(delegate), dev.usbdac.media3.NativePcmKeyedSink, dev.usbdac.media3.NativeDrainOutputSource, dev.usbdac.media3.NativePcmIntervalSink, dev.usbdac.media3.PcmLayoutSink, dev.usbdac.media3.SourcePcmPrecisionSink, dev.usbdac.media3.PcmFrameProgressSource, dev.usbdac.media3.DsdPcmProvenanceSink, dev.usbdac.media3.PlayerRolloverSink, dev.usbdac.media3.PlayerPcmPendingOwnership, dev.usbdac.media3.PlayerPcmOriginSink, dev.usbdac.media3.PlayerPcmOriginScopeSink, ConfiguredSignalFactsSource, ConfiguredStockGuardBinding {
    constructor(delegate: AudioSink, androidOutput: Boolean, unavailableVolume: (() -> Unit)? = null,
        sourceLayouts: PcmSourceLayoutRegistry? = null, onLayout: ((dev.usbdac.media3.PcmLayoutReport?) -> Unit)? = null,
        onAudioTrackInitialized: ((AudioSink.AudioTrackConfig) -> Unit)? = null, onConfigure: (Format) -> Unit) :
        this(delegate, androidOutput, unavailableVolume, sourceLayouts, onLayout, onAudioTrackInitialized, onConfigure, null, null)
    override fun bindStockGuard(identity: Any, current: () -> Boolean) { stockEncodedGuard?.bind(identity, current) }
    override fun unbindStockGuard(identity: Any) { stockEncodedGuard?.unbind(identity) }
    override fun confirmedStockEncoding(identity: Any): Int? = stockEncodedGuard?.confirmedEncoding(identity)
    override fun stockGuardInstalled(): Boolean = stockEncodedGuard != null
    override fun captureConfiguredPhysicalFacts(visit: Long, selectionRevision: Long): ConfiguredSignalPhysicalFacts? =
        configuredFacts?.invoke(visit, selectionRevision) ?: (delegate as? ConfiguredSignalFactsSource)?.captureConfiguredPhysicalFacts(visit, selectionRevision)
    override fun hasUnacceptedOwnedPcm(): Boolean = (delegate as? dev.usbdac.media3.PlayerPcmPendingOwnership)?.hasUnacceptedOwnedPcm() ?: true
    override fun bindOriginDeliveryScope(scope: dev.usbdac.media3.PlayerPcmOriginDeliveryScope?) {
        (delegate as? dev.usbdac.media3.PlayerPcmOriginScopeSink)?.bindOriginDeliveryScope(scope)
    }
    override fun queryOriginAdmission(format: androidx.media3.common.Format, layout: dev.usbdac.media3.PcmLayoutDescriptor?,
        numericKind: dev.usbdac.media3.NativePcmNumericKind, validBits: Int?): dev.usbdac.media3.PlayerPcmOriginAdmission =
        (delegate as? dev.usbdac.media3.PlayerPcmOriginSink)?.queryOriginAdmission(format, layout, numericKind, validBits)
            ?: dev.usbdac.media3.PlayerPcmOriginAdmission.UNAVAILABLE
    override fun beginOrigin(offer: dev.usbdac.media3.PlayerPcmOriginOffer, buffer: java.nio.ByteBuffer) =
        (delegate as? dev.usbdac.media3.PlayerPcmOriginSink)?.beginOrigin(offer, buffer) ?: dev.usbdac.media3.OriginOfferResult.UNAVAILABLE
    override fun retireOriginTrim(offer: dev.usbdac.media3.PlayerPcmOriginOffer, buffer: java.nio.ByteBuffer, trimmedFrames: Long) =
        (delegate as? dev.usbdac.media3.PlayerPcmOriginSink)?.retireOriginTrim(offer, buffer, trimmedFrames) == true
    override fun takeOriginTransfers(buffer: java.nio.ByteBuffer) =
        (delegate as? dev.usbdac.media3.PlayerPcmOriginSink)?.takeOriginTransfers(buffer) ?: emptyList()
    override fun endOriginInput(buffer: java.nio.ByteBuffer) { (delegate as? dev.usbdac.media3.PlayerPcmOriginSink)?.endOriginInput(buffer) }
    override fun cancelOrigin(offer: dev.usbdac.media3.PlayerPcmOriginOffer, reason: dev.usbdac.media3.OriginCancellation) {
        (delegate as? dev.usbdac.media3.PlayerPcmOriginSink)?.cancelOrigin(offer, reason)
    }
    override fun capturePlayerTerminalBoundary(revision: Long) = (delegate as? dev.usbdac.media3.PlayerRolloverSink)?.capturePlayerTerminalBoundary(revision)
    override fun bindPlayerSuccessor(identity: Any?, revision: Long, sameSinkTransition: Boolean) { (delegate as? dev.usbdac.media3.PlayerRolloverSink)?.bindPlayerSuccessor(identity, revision, sameSinkTransition) }
    override fun detachPlayerRetainedLeg(boundary: dev.usbdac.PlayerTerminalBoundary) =
        checkNotNull(delegate as? dev.usbdac.media3.PlayerRolloverSink).detachPlayerRetainedLeg(boundary)
    override fun detachFailedClearOutput(buffer: java.nio.ByteBuffer, originalPosition: Int) =
        (delegate as? dev.usbdac.media3.PlayerRolloverSink)?.detachFailedClearOutput(buffer, originalPosition)
    override fun mayPumpRetainedOrigins(): Boolean = (delegate as? dev.usbdac.media3.PlayerRolloverSink)?.mayPumpRetainedOrigins() ?: true
    override fun hasRetainedOriginInput(buffer: java.nio.ByteBuffer): Boolean = (delegate as? dev.usbdac.media3.PlayerRolloverSink)?.hasRetainedOriginInput(buffer) == true
    override fun writeRetainedOrigin(buffer: java.nio.ByteBuffer, mapping: dev.usbdac.media3.PlayerPcmFrameMapping, progress: () -> dev.usbdac.PlayerPcmProgress,
        process: (java.nio.ByteBuffer) -> dev.usbdac.PlayerPcmProcessResult): Boolean =
        (delegate as? dev.usbdac.media3.PlayerRolloverSink)?.writeRetainedOrigin(buffer, mapping, progress, process) == true
    override fun advanceRetainedOrigins(frontier: dev.usbdac.PlayerPcmTransformFrontier) {
        (delegate as? dev.usbdac.media3.PlayerRolloverSink)?.advanceRetainedOrigins(frontier)
    }
    override fun cancelRetainedOrigins(reason: dev.usbdac.media3.OriginCancellation) {
        (delegate as? dev.usbdac.media3.PlayerRolloverSink)?.cancelRetainedOrigins(reason)
    }
    override fun noteRetainedNativeInput(buffer: java.nio.ByteBuffer, completed: Boolean) { (delegate as? dev.usbdac.media3.PlayerRolloverSink)?.noteRetainedNativeInput(buffer, completed) }
    override fun retainedDsdBlock() = (delegate as? dev.usbdac.media3.PlayerRolloverSink)?.retainedDsdBlock()
    override fun retainedNativeBlock() = (delegate as? dev.usbdac.media3.PlayerRolloverSink)?.retainedNativeBlock()
    override fun retainedNativeSourceTerminal(occurrence: dev.usbdac.media3.NativePcmOccurrence) =
        (delegate as? dev.usbdac.media3.PlayerRolloverSink)?.retainedNativeSourceTerminal(occurrence)
    override fun playerTransformedNativeProgress() = (delegate as? dev.usbdac.media3.PlayerRolloverSink)?.playerTransformedNativeProgress()
    override fun playerTransformedNativeTerminal(occurrence: dev.usbdac.media3.NativePcmOccurrence) =
        (delegate as? dev.usbdac.media3.PlayerRolloverSink)?.playerTransformedNativeTerminal(occurrence)
    override fun playerTransformDependencies() =
        (delegate as? dev.usbdac.media3.PlayerRolloverSink)?.playerTransformDependencies() ?: emptyList()
    override fun captureFailedPlayerTrim(buffer: java.nio.ByteBuffer) =
        (delegate as? dev.usbdac.media3.PlayerRolloverSink)?.captureFailedPlayerTrim(buffer)
    override fun detachFrozenPlayerPcm(buffer: java.nio.ByteBuffer, snapshot: dev.usbdac.media3.PlayerPcmTrimSnapshot) =
        (delegate as? dev.usbdac.media3.PlayerRolloverSink)?.detachFrozenPlayerPcm(buffer, snapshot)
    private var retirementProviders: RetirementAudioOutputProviders? = null
    fun bindRetirementProviders(providers: RetirementAudioOutputProviders) { check(retirementProviders == null); retirementProviders = providers }
    private var lastLayout: dev.usbdac.media3.PcmLayoutReport? = null
    override fun setListener(listener: AudioSink.Listener) {
        if (!androidOutput || onAudioTrackInitialized == null && stockEncodedGuard == null) {
            delegate.setListener(listener)
            return
        }
        delegate.setListener(object : AudioSink.Listener by listener {
            override fun onAudioTrackInitialized(audioTrackConfig: AudioSink.AudioTrackConfig) {
                if (stockEncodedGuard != null) {
                    actualTrackEncoded = !androidx.media3.common.util.Util.isEncodingLinearPcm(audioTrackConfig.encoding)
                    if (actualTrackEncoded == false) delegate.setVolume(java.lang.Float.intBitsToFloat(stockEncodedGuard.gainBitsForReplay()))
                    else if (!stockEncodedGuard.permitsEncoded()) { delegate.pause(); stockEncodedGuard.blocked() }
                }
                onAudioTrackInitialized?.invoke(audioTrackConfig)
                listener.onAudioTrackInitialized(audioTrackConfig)
            }
            override fun onPositionAdvancing(playoutStartSystemTimeMs: Long) = listener.onPositionAdvancing(playoutStartSystemTimeMs)
            override fun onOffloadBufferEmptying() = listener.onOffloadBufferEmptying()
            override fun onOffloadBufferFull() = listener.onOffloadBufferFull()
            override fun onAudioSinkError(audioSinkError: Exception) = listener.onAudioSinkError(audioSinkError)
            override fun onAudioCapabilitiesChanged() = listener.onAudioCapabilitiesChanged()
            override fun onAudioTrackReleased(audioTrackConfig: AudioSink.AudioTrackConfig) = listener.onAudioTrackReleased(audioTrackConfig)
            override fun onSilenceSkipped() = listener.onSilenceSkipped()
            override fun onAudioSessionIdChanged(audioSessionId: Int) = listener.onAudioSessionIdChanged(audioSessionId)
        })
    }
    override fun beginDsdPcmBlock(evidence: dev.usbdac.media3.DsdConversionSpanEvidence, buffer: java.nio.ByteBuffer,
        firstPcmFrame: Long, frameCount: Int, listener: dev.usbdac.media3.DsdPcmAcceptanceListener): Boolean =
        (delegate as? dev.usbdac.media3.DsdPcmProvenanceSink)?.beginDsdPcmBlock(evidence, buffer, firstPcmFrame, frameCount, listener) == true
    override fun endDsdPcmBlock(key: dev.usbdac.media3.DsdConversionSpanKey, discardedFrames: Int) {
        (delegate as? dev.usbdac.media3.DsdPcmProvenanceSink)?.endDsdPcmBlock(key, discardedFrames)
    }
    override fun abandonDsdPcmBlock(key: dev.usbdac.media3.DsdConversionSpanKey) {
        (delegate as? dev.usbdac.media3.DsdPcmProvenanceSink)?.abandonDsdPcmBlock(key)
    }
    override fun pcmFrameProgress(): dev.usbdac.media3.PcmFrameProgress? =
        (delegate as? dev.usbdac.media3.PcmFrameProgressSource)?.pcmFrameProgress()
    override fun supportsSourcePcmPrecision(format: androidx.media3.common.Format, layout: dev.usbdac.media3.PcmLayoutDescriptor,
        kind: dev.usbdac.media3.NativePcmNumericKind, validBits: Int?): Boolean =
        (delegate as? dev.usbdac.media3.SourcePcmPrecisionSink)?.supportsSourcePcmPrecision(format, layout, kind, validBits)
            ?: supportsPcmLayout(format, layout)
    override fun configureSourcePcmPrecision(evidence: dev.usbdac.media3.PcmNumericDescriptor) {
        (delegate as? dev.usbdac.media3.SourcePcmPrecisionSink)?.configureSourcePcmPrecision(evidence)
    }
    override fun clearSourcePcmPrecision() { (delegate as? dev.usbdac.media3.SourcePcmPrecisionSink)?.clearSourcePcmPrecision() }
    override fun beginSourcePcmBlock(occurrence: dev.usbdac.media3.NativePcmOccurrence, buffer: java.nio.ByteBuffer) {
        (delegate as? dev.usbdac.media3.SourcePcmPrecisionSink)?.beginSourcePcmBlock(occurrence, buffer)
    }
    override fun finishSourcePcmBlock(buffer: java.nio.ByteBuffer) {
        (delegate as? dev.usbdac.media3.SourcePcmPrecisionSink)?.finishSourcePcmBlock(buffer)
    }
    override fun supportsPcmLayout(format: Format, layout: dev.usbdac.media3.PcmLayoutDescriptor): Boolean =
        if (androidOutput) format.channelMask == dev.usbdac.media3.PcmLayouts.androidMask(layout) && delegate.supportsFormat(format)
        else (delegate as? dev.usbdac.media3.PcmLayoutSink)?.supportsPcmLayout(format, layout) == true
    override fun configurePcmLayout(config: AudioSink.AudioSinkConfig, layout: dev.usbdac.media3.PcmLayoutDescriptor) {
        lastLayout = null; onLayout?.invoke(null)
        if (androidOutput) {
            if (!supportsPcmLayout(config.format, layout)) throw AudioSink.ConfigurationException("PCM layout unsupported", config.format)
            delegate.configure(config); onConfigure(config.format); return
        }
        val target = delegate as? dev.usbdac.media3.PcmLayoutSink ?: throw AudioSink.ConfigurationException("PCM layout unsupported", config.format)
        target.configurePcmLayout(config, layout); onConfigure(config.format)
    }
    override fun nativeDrainOutput() = (delegate as? dev.usbdac.media3.NativeDrainOutputSource)?.nativeDrainOutput()
    override fun beginNativeInterval(block: dev.usbdac.media3.NativePcmIntervalBlock, buffer: java.nio.ByteBuffer) { (delegate as? dev.usbdac.media3.NativePcmIntervalSink)?.beginNativeInterval(block, buffer) }
    override fun finishNativeIntervalBlock(buffer: java.nio.ByteBuffer) { (delegate as? dev.usbdac.media3.NativePcmIntervalSink)?.finishNativeIntervalBlock(buffer) }
    override fun sealNativeInterval(occurrence: dev.usbdac.media3.NativePcmOccurrence) { (delegate as? dev.usbdac.media3.NativePcmIntervalSink)?.sealNativeInterval(occurrence) }
    override fun acceptedNativeInterval(occurrence: dev.usbdac.media3.NativePcmOccurrence) = (delegate as? dev.usbdac.media3.NativePcmIntervalSink)?.acceptedNativeInterval(occurrence)
    override fun supportsNativePcmKeys(): Boolean = (delegate as? dev.usbdac.media3.NativePcmKeyedSink)?.supportsNativePcmKeys() == true
    override fun beginNativePcmBlock(key: dev.usbdac.media3.NativePcmBlockKey, channel: dev.usbdac.media3.NativePcmObservationChannel, buffer: java.nio.ByteBuffer): Boolean =
        (delegate as? dev.usbdac.media3.NativePcmKeyedSink)?.beginNativePcmBlock(key, channel, buffer) ?: false
    override fun supportsFormat(format: Format): Boolean = getFormatSupport(format) != AudioSink.SINK_FORMAT_UNSUPPORTED
    override fun getFormatSupport(format: Format): Int {
        if (format.sampleMimeType != MimeTypes.AUDIO_RAW) return if (stockEncodedGuard != null) delegate.getFormatSupport(format) else AudioSink.SINK_FORMAT_UNSUPPORTED
        if (!androidOutput && format.channelCount > 2) {
            val layout = dev.usbdac.media3.PcmLayouts.fromAndroidMask(format.channelMask, dev.usbdac.media3.PcmLayoutEvidence.TRUSTED_CALLER)
            if (layout == null) {
                // Codec capability queries commonly omit the mask. This is only a
                // prospective decoder query; configure still requires real evidence.
                val prospective = format.channelMask == Format.NO_VALUE && format.channelCount in 3..8 &&
                    format.sampleRate > 0 && format.pcmEncoding in setOf(androidx.media3.common.C.ENCODING_PCM_16BIT,
                        androidx.media3.common.C.ENCODING_PCM_24BIT, androidx.media3.common.C.ENCODING_PCM_32BIT)
                return if (prospective) AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY else AudioSink.SINK_FORMAT_UNSUPPORTED
            }
            return if (supportsPcmLayout(format, layout)) AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY else AudioSink.SINK_FORMAT_UNSUPPORTED
        }
        return delegate.getFormatSupport(format)
    }
    override fun getFormatOffloadSupport(format: Format): AudioOffloadSupport = AudioOffloadSupport.DEFAULT_UNSUPPORTED
    override fun configure(audioSinkConfig: AudioSink.AudioSinkConfig) {
        if (stockEncodedGuard != null) actualTrackEncoded = null
        lastLayout = null; onLayout?.invoke(null)
        if (!androidOutput && audioSinkConfig.format.channelCount > 2) {
            val source = sourceLayouts?.evidence(audioSinkConfig.mediaPeriodId, audioSinkConfig.format)
            val decoder = sourceLayouts?.decoderEvidence(audioSinkConfig)
            if (source != null && decoder != null && source.layout.orderedChannels != decoder.orderedChannels)
                throw AudioSink.ConfigurationException("PCM layout evidence disagrees", audioSinkConfig.format)
            val layout = decoder ?: source?.layout ?: throw AudioSink.ConfigurationException("PCM layout evidence unavailable", audioSinkConfig.format)
            val target = delegate as? dev.usbdac.media3.PcmLayoutSink ?: throw AudioSink.ConfigurationException("PCM layout unsupported", audioSinkConfig.format)
            target.configurePcmLayout(audioSinkConfig, layout)
        } else delegate.configure(audioSinkConfig)
        onConfigure(audioSinkConfig.format)
    }
    override fun handleBuffer(buffer: java.nio.ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
        val result = try { super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount) } catch (error: Exception) {
            lastLayout = null; onLayout?.invoke(null); throw error
        }
        val current = (delegate as? dev.usbdac.media3.PcmLayoutReportSource)?.pcmLayoutReport()
        if (current != lastLayout) { lastLayout = current; onLayout?.invoke(current) }
        return result
    }
    override fun setAudioOutputProvider(provider: AudioOutputProvider) {
        if (stockEncodedGuard != null) throw UnsupportedOperationException("Configured stock output provider is fixed")
        if (!androidOutput) throw UnsupportedOperationException("Audio output providers cannot replace direct output")
        val observers = retirementProviders
        if (observers == null) { delegate.setAudioOutputProvider(provider); return }
        val attempt = observers.prepare(provider) ?: return
        try { delegate.setAudioOutputProvider(attempt.wrapped); observers.installed(attempt) }
        catch (error: Throwable) { observers.installationUnknown(attempt, error); throw error }
    }
    private var actualTrackEncoded: Boolean? = null
    override fun flush() { actualTrackEncoded = null; delegate.flush() }
    override fun reset() { actualTrackEncoded = null; delegate.reset() }
    override fun release() { actualTrackEncoded = null; delegate.release() }
    override fun setVolume(volume: Float) {
        stockEncodedGuard?.setGain(volume)
        if (stockEncodedGuard == null || actualTrackEncoded == false || actualTrackEncoded == true && volume == 1f) delegate.setVolume(volume)
        if (stockEncodedGuard != null && actualTrackEncoded == true && volume != 1f) { delegate.pause(); stockEncodedGuard.blocked() }
        if (!androidOutput && volume < 1f) unavailableVolume?.invoke()
    }
}
