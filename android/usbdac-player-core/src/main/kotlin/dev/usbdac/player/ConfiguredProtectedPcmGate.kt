package dev.usbdac.player

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import dev.usbdac.DacErrorCode
import dev.usbdac.DacException
import java.nio.ByteBuffer

/** Per-buffer readable-decoder barrier on one already admitted configured PCM endpoint. */
@OptIn(UnstableApi::class)
internal class ConfiguredProtectedPcmGate(private val target: AudioSink, private val binding: PcmEndpointBinding) :
    ForwardingAudioSink(target), PlatformDrmAudioSink, ClearPcmSinkCapabilities, ConfiguredSignalFactsSource, dev.usbdac.media3.PlayerPcmOriginSink, dev.usbdac.media3.PlayerPcmOriginScopeSink {
    override fun captureConfiguredPhysicalFacts(visit: Long, selectionRevision: Long): ConfiguredSignalPhysicalFacts? =
        if (binding.isCurrent()) (target as? ConfiguredSignalFactsSource)?.captureConfiguredPhysicalFacts(visit, selectionRevision) else null
    override fun bindOriginDeliveryScope(scope: dev.usbdac.media3.PlayerPcmOriginDeliveryScope?) {
        (target as? dev.usbdac.media3.PlayerPcmOriginScopeSink)?.bindOriginDeliveryScope(scope)
    }
    override fun queryOriginAdmission(format: androidx.media3.common.Format, layout: dev.usbdac.media3.PcmLayoutDescriptor?,
        numericKind: dev.usbdac.media3.NativePcmNumericKind, validBits: Int?) =
        (target as? dev.usbdac.media3.PlayerPcmOriginSink)?.queryOriginAdmission(format, layout, numericKind, validBits)
            ?: dev.usbdac.media3.PlayerPcmOriginAdmission.UNAVAILABLE
    override fun beginOrigin(offer: dev.usbdac.media3.PlayerPcmOriginOffer, buffer: ByteBuffer): dev.usbdac.media3.OriginOfferResult {
        if (!binding.isCurrent() || protectedContent && (!permit || readAuthority?.canCopy(buffer) != true))
            return dev.usbdac.media3.OriginOfferResult.UNAVAILABLE
        return (target as? dev.usbdac.media3.PlayerPcmOriginSink)?.beginOrigin(offer, buffer)
            ?: dev.usbdac.media3.OriginOfferResult.UNAVAILABLE
    }
    override fun retireOriginTrim(offer: dev.usbdac.media3.PlayerPcmOriginOffer, buffer: ByteBuffer, trimmedFrames: Long): Boolean =
        binding.isCurrent() && (!protectedContent || readAuthority?.canCopy(buffer) == true) &&
            (target as? dev.usbdac.media3.PlayerPcmOriginSink)?.retireOriginTrim(offer, buffer, trimmedFrames) == true
    override fun takeOriginTransfers(buffer: ByteBuffer) =
        (target as? dev.usbdac.media3.PlayerPcmOriginSink)?.takeOriginTransfers(buffer) ?: emptyList()
    override fun endOriginInput(buffer: ByteBuffer) { (target as? dev.usbdac.media3.PlayerPcmOriginSink)?.endOriginInput(buffer) }
    override fun cancelOrigin(offer: dev.usbdac.media3.PlayerPcmOriginOffer, reason: dev.usbdac.media3.OriginCancellation) {
        (target as? dev.usbdac.media3.PlayerPcmOriginSink)?.cancelOrigin(offer, reason)
    }
    private var protectedContent = false
    private var readAuthority: PlatformDrmReadAuthority? = null
    override fun bindPlatformReadAuthority(authority: PlatformDrmReadAuthority?) { readAuthority = authority }
    private var permit = false
    private var protectedBytesOffered = false
    private var producerLayout: PlatformProducerLayout? = null
    private var configuredFormat: androidx.media3.common.Format = androidx.media3.common.Format.Builder().build()
    override val clearPcmCapabilityTarget: AudioSink? get() = if (binding.isCurrent()) target else null
    override fun armProtectedRollover(): Boolean = false
    override fun beginPlatformCapability(protectedContent: Boolean) { this.protectedContent = protectedContent }
    override fun endPlatformCapability() = Unit
    override fun stagePlatformOutput(protectedContent: Boolean, layout: PlatformProducerLayout?) {
        this.protectedContent = protectedContent
        producerLayout = layout
    }
    override fun configure(config: AudioSink.AudioSinkConfig) {
        configuredFormat = config.format
        val layout = producerLayout
        if (protectedContent && config.format.channelCount > 2) {
            if (layout == null || layout.channelCount != config.format.channelCount || layout.sampleRate != config.format.sampleRate ||
                layout.pcmEncoding != config.format.pcmEncoding || layout.positions.size != layout.channelCount)
                throw AudioSink.ConfigurationException("protected PCM decoder layout unavailable", config.format)
            val descriptor = dev.usbdac.media3.PcmLayoutDescriptor(layout.positions.mapIndexed { index, position -> dev.usbdac.CaptureChannel(index, position) },
                dev.usbdac.media3.PcmLayoutEvidence.DECODER_CHANNEL_LAYOUT, binding.configurationRevision)
            val sink = target as? dev.usbdac.media3.PcmLayoutSink
                ?: throw AudioSink.ConfigurationException("configured endpoint cannot admit named PCM", config.format)
            sink.configurePcmLayout(config, descriptor)
        } else target.configure(config)
    }
    override fun beginPlatformBuffer(protectedContent: Boolean, permitsDirect: Boolean, report: PlatformDrmReportContext?) {
        this.protectedContent = protectedContent
        permit = !protectedContent || permitsDirect && report != null && report.trust == PlatformDrmTrust.CLEAR_PCM &&
            report.selected?.period == binding.period && report.binding.period == binding.period &&
            report.binding === binding.visitToken && readAuthority?.let { authority ->
                authority.binding === report.binding && authority.visitId == report.selected?.visitId &&
                    authority.selectionRevision == report.selected?.revision && authority.isCurrent()
            } == true && binding.isCurrent()
    }
    override fun endPlatformBuffer() { permit = false }
    override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
        check(binding.isCurrent()) { "configured PCM endpoint binding expired" }
        if (protectedContent && (!permit || readAuthority?.canCopy(buffer) != true)) throw AudioSink.WriteException(DacErrorCode.UNSUPPORTED.ordinal, configuredFormat, false).also {
            it.initCause(DacException(DacErrorCode.UNSUPPORTED, "protected PCM decoder output is not admitted"))
        }
        if (protectedContent && buffer.hasRemaining()) protectedBytesOffered = true
        return target.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
    }
    override fun playToEndOfStream() {
        if (protectedContent && (target as? dev.usbdac.media3.PlayerPcmPendingOwnership)?.hasUnacceptedOwnedPcm() != false &&
            readAuthority?.isCurrent() != true)
            throw AudioSink.WriteException(DacErrorCode.INVALID_STATE.ordinal, configuredFormat, false)
        target.playToEndOfStream()
    }
    override fun isEnded(): Boolean = if (protectedContent &&
        (target as? dev.usbdac.media3.PlayerPcmPendingOwnership)?.hasUnacceptedOwnedPcm() != false &&
        readAuthority?.isCurrent() != true) false else target.isEnded
    override fun protectedAcceptance(): PlatformDrmPcmRoutingSink.Acceptance? = null
    override fun confirmsNoProtectedDirectOutput(): Boolean = !protectedBytesOffered
    override fun requestPlatformRestartRetirement(marker: Any): Boolean = false
    override fun cancelPlatformRestartRetirement(marker: Any): Boolean = false
    override fun advancePlatformRestartRetirement(marker: Any, shouldPlay: Boolean): PlatformRestartRetirement =
        PlatformRestartRetirement.Unavailable("configured PCM endpoint requires actual retirement")
    override fun flush() { protectedBytesOffered = false; permit = false; readAuthority = null; super.flush() }
}
