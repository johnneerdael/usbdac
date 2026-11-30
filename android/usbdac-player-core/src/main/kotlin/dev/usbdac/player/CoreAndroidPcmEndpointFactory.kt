@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.usbdac.player

import android.content.Context
import android.media.AudioTrack
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.exoplayer.audio.AudioOutput
import androidx.media3.exoplayer.audio.AudioOutputProvider
import androidx.media3.exoplayer.audio.AudioTrackAudioOutput
import androidx.media3.exoplayer.audio.AudioTrackAudioOutputProvider
import dev.usbdac.DacErrorCode
import dev.usbdac.DacException
import dev.usbdac.PcmOutput
import dev.usbdac.StreamEncoding
import dev.usbdac.StreamRequest
import dev.usbdac.WriteFormat
import dev.usbdac.media3.OpenedOutput
import dev.usbdac.media3.OutputSource
import dev.usbdac.media3.OutputSupport
import dev.usbdac.media3.OutputFormatSupport
import dev.usbdac.media3.LayoutAwareOutputSource
import dev.usbdac.media3.LayoutOpenedOutput
import dev.usbdac.media3.PcmLayoutDescriptor
import dev.usbdac.media3.PcmLayoutEvidence
import dev.usbdac.media3.PcmLayoutRequest
import dev.usbdac.media3.PcmLayoutSupport
import dev.usbdac.media3.PcmLayouts
import dev.usbdac.media3.PlayerPcmOriginOutputCapability
import dev.usbdac.media3.PlayerPcmOriginAdmission
import dev.usbdac.media3.NativePcmNumericKind
import dev.usbdac.media3.PcmTargetWriteContext
import dev.usbdac.media3.UsbDacAudioSink

/** Creates one system-Android endpoint for one revision-fenced Player binding. */
internal class CoreAndroidPcmEndpointFactory(
    context: Context,
    private val retirement: PlaybackRetirementRegistry,
    private val audit: OutputFactoryAudit?,
    private val attributes: AudioAttributes,
    private val onMedia3Volume: (Float) -> Unit,
    private val effectiveGain: (Float) -> Float,
) : PcmContinuationEndpointFactory {
    private enum class Mode { NONE, SINK_FRONT, RAW_CONTINUATION, CLOSED }
    private class Prepared(val owner: Any, val contract: PcmTargetContract,
        val config: AudioOutputProvider.OutputConfig) : PcmTargetPreparation { var used = false }
    private val app = context.applicationContext
    override fun create(binding: PcmEndpointBinding): PcmContinuationEndpoint = Endpoint(binding)

    private inner class Endpoint(private val binding: PcmEndpointBinding) : PcmContinuationEndpoint {
        private var mode = Mode.NONE
        private var intent = PcmEndpointIntent(false, 1f, 0)
        private var media3Volume = 1f
        private var explicitIntent = false
        private fun currentGain(): Float = if (explicitIntent) intent.gain else effectiveGain(media3Volume).coerceIn(0f, 1f)
        private fun applyGain() { audioOutput?.setVolume(currentGain()) }
        private var target: AudioOutputPcmTarget? = null
        private var audioOutput: AudioOutput? = null
        private var retirementFence: ObservedAndroidAudioOutputProvider.PlayerRetirementFence? = null
        private var physicalFormat: WriteFormat? = null
        private val observer: ObservedAndroidAudioOutputProvider
        private val provider: AudioOutputProvider
        init {
            audit?.beforeFactory(OutputFactoryAudit.Factory.ANDROID_AUDIO_OUTPUT)
            val construction = retirement.register("AUDIO_PROVIDER_CONSTRUCTION")
            try {
                val original = AudioTrackAudioOutputProvider.Builder(app).build()
                val tracked = RetirementAudioOutputProviders(retirement, original).initial
                observer = ObservedAndroidAudioOutputProvider(tracked) { }
                provider = observer
                construction.releaseRequested(); construction.quiescent()
            } catch (failure: Throwable) {
                construction.unknown("provider construction disposition unknown: ${failure.javaClass.simpleName}")
                throw failure
            }
        }

        private fun mediaFormat(format: WriteFormat): Format {
            val encoding = when {
                format.encoding == StreamEncoding.PCM_FLOAT32 && format.subslotBytes == 4 && format.validBits == 32 -> C.ENCODING_PCM_FLOAT
                format.encoding == StreamEncoding.PCM && format.subslotBytes == 2 && format.validBits == 16 -> C.ENCODING_PCM_16BIT
                format.encoding == StreamEncoding.PCM && format.subslotBytes == 3 && format.validBits == 24 -> C.ENCODING_PCM_24BIT
                format.encoding == StreamEncoding.PCM && format.subslotBytes == 4 && format.validBits in 1..32 -> C.ENCODING_PCM_32BIT
                else -> throw DacException(DacErrorCode.UNSUPPORTED, "androidPcmContractUnavailable: exact PCM encoding")
            }
            return Format.Builder().setSampleMimeType(MimeTypes.AUDIO_RAW).setSampleRate(format.sampleRate)
                .setChannelCount(format.channels).setPcmEncoding(encoding).build()
        }
        private fun config(format: WriteFormat, layout: PcmLayoutDescriptor? = null): AudioOutputProvider.OutputConfig {
            if (format.channels > 2 && layout == null)
                throw DacException(DacErrorCode.UNSUPPORTED, "androidPcmContractUnavailable: channel layout unknown")
            val media = mediaFormat(format)
            val request = AudioOutputProvider.FormatConfig.Builder(media).setAudioAttributes(attributes)
                .setEnableOffload(false).setEnableTunneling(false).build()
            if (provider.getFormatSupport(request).supportLevel != AudioOutputProvider.FORMAT_SUPPORTED_DIRECTLY)
                throw DacException(DacErrorCode.UNSUPPORTED, "androidPcmContractUnavailable: format unsupported")
            val output = provider.getOutputConfig(request)
            val expectedMask = layout?.let { PcmLayouts.androidMask(it) }
            if (output.isOffload || output.isTunneling || output.encoding != media.pcmEncoding ||
                output.sampleRate != format.sampleRate || Integer.bitCount(output.channelMask) != format.channels ||
                (layout != null && (expectedMask == null || output.channelMask != expectedMask)) || output.audioSessionId != 0)
                throw DacException(DacErrorCode.UNSUPPORTED, "androidPcmContractUnavailable: output contract differs")
            return output
        }
        @Synchronized override fun prepareTarget(contract: PcmTargetContract): PcmTargetPreparation {
            check(binding.isCurrent() && mode == Mode.NONE && target == null)
            require(contract.targetNumeric.storageBits == contract.format.subslotBytes * 8 &&
                contract.targetNumeric.floatingPoint == (contract.format.encoding == StreamEncoding.PCM_FLOAT32) &&
                (contract.targetNumeric.floatingPoint || contract.targetNumeric.provenValidBits == contract.format.validBits))
            return Prepared(this, contract, config(contract.format, contract.processedLayout))
        }
        @Synchronized override fun commitTarget(prepared: PcmTargetPreparation, usbReleased: PlayerPhysicalRetirement): BoundPcmTarget {
            val candidate = prepared as? Prepared ?: throw IllegalArgumentException("foreign PCM preparation")
            check(candidate.owner === this && binding.isCurrent() && mode == Mode.NONE && target == null && !candidate.used && usbReleased.isReleased())
            candidate.used = true
            val opened = openTarget(candidate.config, candidate.contract.format)
            mode = Mode.RAW_CONTINUATION
            val issuer = dev.usbdac.media3.PcmTargetContextIssuer(candidate.contract.anchorUs, candidate.contract.globalGeneratedFrame, Any(),
                candidate.contract.occurrence, candidate.contract.sourceNumeric, candidate.contract.processedLayout) {
                binding.isCurrent() && mode == Mode.RAW_CONTINUATION && target === opened
            }
            val inputFormat = candidate.contract.format
            val physical = if (inputFormat.encoding == StreamEncoding.PCM && inputFormat.subslotBytes == 4)
                inputFormat.copy(validBits = 32) else inputFormat
            physicalFormat = physical
            return BoundPcmTarget(opened, inputFormat, PcmTargetEvidence(observer.currentGeneration() ?: 0L, false, physical,
                    ConfiguredActualOutput.ANDROID_SYSTEM, ConfiguredFrameDomain.ANDROID, playbackHeadObserved = true),
                current = { binding.isCurrent() && mode == Mode.RAW_CONTINUATION && target === opened },
                prepare = { buffer, block -> issuer.bind(opened, buffer, block) },
                receipt = { opened.lastPlayerPhysicalWrite()?.let { dev.usbdac.PlayerPcmWriteReceipt(it.acceptedBytes, it.acceptanceCertain) } })
        }
        private fun openTarget(config: AudioOutputProvider.OutputConfig, format: WriteFormat): AudioOutputPcmTarget {
            check(binding.isCurrent() && target == null && mode != Mode.CLOSED)
            check(retirementFence?.status()?.let { it == ObservedAndroidAudioOutputProvider.PlayerFenceState.RELEASED } != false) {
                "previous Android output retirement is unresolved"
            }
            val output = provider.getAudioOutput(config)
            val track: AudioTrack
            val generation: Long
            try {
                track = (output as? AudioTrackAudioOutput)?.audioTrack
                    ?: throw IllegalStateException("Android output has no observable AudioTrack")
                check(track.state == AudioTrack.STATE_INITIALIZED && track.sampleRate == config.sampleRate &&
                    track.format.encoding == config.encoding && track.format.channelMask == config.channelMask &&
                    (config.audioSessionId == 0 || track.audioSessionId == config.audioSessionId)) {
                    "opened Android track differs from admitted PCM configuration"
                }
                generation = checkNotNull(observer.currentGeneration())
            } catch (failure: Throwable) {
                try { output.release() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
                retirementFence = observer.capturePlayerRetirementFence()
                throw failure
            }
            var firstContext: PcmTargetWriteContext? = null
            var epochRevoked = false
            val evidence = object : AudioOutputPcmPhysicalReceipt {
                override fun readRawHead(): Long? = try { track.playbackHeadPosition.toLong() and 0xffffffffL } catch (_: RuntimeException) { null }
                override fun releaseProved(): Boolean = track.state == AudioTrack.STATE_UNINITIALIZED && observer.snapshot(generation)?.retired == true
                override fun admissionCurrent(): Boolean = binding.isCurrent() && mode != Mode.CLOSED && !epochRevoked
                override fun accepted(frames: Long) { check(observer.accepted(generation, frames)) }
                // This endpoint binding is tied to one seek epoch. A flush requires a fresh endpoint.
                override fun onFlush() { firstContext = null; epochRevoked = true }
                override fun provesWrite(buffer: java.nio.ByteBuffer, before: Int, after: Int, failure: Throwable?): Boolean = false
                override fun ownsEpoch(context: PcmTargetWriteContext): Boolean {
                    if (!binding.isCurrent() || epochRevoked) return false
                    val first = firstContext
                    if (first == null) { firstContext = context; return true }
                    return context.sameOutputEpoch(first)
                }
            }
            val opened = AudioOutputPcmTarget(output, format, evidence) { retirementFence = observer.capturePlayerRetirementFence() }
            try {
                output.setVolume(currentGain())
                if (intent.playing) opened.play()
                audioOutput = output
                target = opened
                return opened
            } catch (failure: Throwable) {
                try { opened.close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
                retirementFence = observer.capturePlayerRetirementFence()
                throw failure
            }
        }
        private val source = object : LayoutAwareOutputSource, PlayerPcmOriginOutputCapability {
            override fun queryOriginOutput(format: Format, layout: PcmLayoutDescriptor?, numericKind: NativePcmNumericKind,
                validBits: Int?): PlayerPcmOriginAdmission {
                if (!binding.isCurrent()) return PlayerPcmOriginAdmission.UNAVAILABLE
                val encoding = if (numericKind == NativePcmNumericKind.IEEE_FLOAT32) StreamEncoding.PCM_FLOAT32 else StreamEncoding.PCM
                val tuple = WriteFormat(format.sampleRate, format.channelCount, 4, 32, format.sampleRate, encoding)
                return try { config(tuple, layout); PlayerPcmOriginAdmission.AVAILABLE }
                catch (_: DacException) { PlayerPcmOriginAdmission.UNAVAILABLE }
            }
            override fun formatSupport(request: StreamRequest): OutputSupport {
                val slot = when (request.encoding) { StreamEncoding.PCM_FLOAT32 -> 4; StreamEncoding.PCM -> request.bitDepth / 8; else -> 0 }
                val format = WriteFormat(request.sampleRate, request.channels, slot, request.bitDepth, request.sampleRate, request.encoding)
                return try { config(format); OutputSupport(OutputFormatSupport.DIRECT, request, request) }
                catch (_: Exception) { OutputSupport(OutputFormatSupport.UNSUPPORTED, request, reason = "Android PCM contract unavailable") }
            }
            override fun open(request: StreamRequest): OpenedOutput {
                check(binding.isCurrent() && mode == Mode.NONE)
                val slot = when (request.encoding) { StreamEncoding.PCM_FLOAT32 -> 4; StreamEncoding.PCM -> request.bitDepth / 8; else -> 0 }
                val format = WriteFormat(request.sampleRate, request.channels, slot, request.bitDepth, request.sampleRate, request.encoding)
                val opened = openTarget(config(format), format)
                mode = Mode.SINK_FRONT
                return OpenedOutput(opened, format, request)
            }
            override fun layoutSupport(request: PcmLayoutRequest): PcmLayoutSupport {
                val input = request.request
                val slot = when (input.encoding) { StreamEncoding.PCM_FLOAT32 -> 4; StreamEncoding.PCM -> input.bitDepth / 8; else -> 0 }
                val tuple = WriteFormat(input.sampleRate, input.channels, slot, input.bitDepth, input.sampleRate, input.encoding)
                return try { config(tuple, request.layout); PcmLayoutSupport.EXACT_CACHED } catch (_: Exception) { PcmLayoutSupport.UNSUPPORTED }
            }
            override fun openLayout(request: PcmLayoutRequest): LayoutOpenedOutput {
                check(binding.isCurrent() && mode == Mode.NONE)
                val input = request.request
                val slot = when (input.encoding) { StreamEncoding.PCM_FLOAT32 -> 4; StreamEncoding.PCM -> input.bitDepth / 8; else -> 0 }
                val format = WriteFormat(input.sampleRate, input.channels, slot, input.bitDepth, input.sampleRate, input.encoding)
                val actualConfig = config(format, request.layout)
                val canonical = checkNotNull(PcmLayouts.fromAndroidMask(actualConfig.channelMask, PcmLayoutEvidence.SUPPLIED_OUTPUT,
                    request.layout.descriptorRevision))
                val inputPositions = request.layout.orderedChannels.map { it.position }
                val map = canonical.orderedChannels.map { inputPositions.indexOf(it.position) }
                check(map.all { it >= 0 } && map.distinct().size == input.channels)
                val opened = openTarget(actualConfig, format)
                mode = Mode.SINK_FRONT
                return LayoutOpenedOutput(OpenedOutput(opened, format, input), canonical, map)
            }
            override fun close(output: OpenedOutput) { output.output.close(); target = null; audioOutput = null; if (mode != Mode.CLOSED) mode = Mode.NONE }
            override fun takeLookAgain(): Boolean = false
            override fun setVolumeMultiplier(multiplier: Float) {
                require(multiplier.isFinite())
                media3Volume = multiplier.coerceIn(0f, 1f)
                onMedia3Volume(media3Volume)
                if (!explicitIntent) applyGain()
            }
        }
        override val audioSink = UsbDacAudioSink(source)
        @Synchronized override fun setIntent(intent: PcmEndpointIntent) {
            check(intent.revision >= this.intent.revision && mode != Mode.CLOSED && binding.isCurrent())
            this.intent = intent
            explicitIntent = true
            applyGain()
            target?.let { if (intent.playing) it.play() else it.pause() }
        }
        @Synchronized override fun currentEvidence(): PcmTargetEvidence? {
            val generation = observer.currentGeneration() ?: return null
            val snapshot = observer.snapshot(generation) ?: return null
            if (snapshot.retired || target == null) return null
            return PcmTargetEvidence(generation, snapshot.routedDeviceId != null, physicalFormat,
                ConfiguredActualOutput.ANDROID_SYSTEM, ConfiguredFrameDomain.ANDROID, playbackHeadObserved = snapshot.playbackAdvanced)
        }
        @Synchronized override fun retirement(): PlayerAndroidRetirement {
            val fence = retirementFence ?: observer.capturePlayerRetirementFence()
            return PlayerAndroidRetirement {
                when (fence.status()) {
                    ObservedAndroidAudioOutputProvider.PlayerFenceState.PENDING -> PlayerAndroidRetirementState.PENDING
                    ObservedAndroidAudioOutputProvider.PlayerFenceState.RELEASED -> PlayerAndroidRetirementState.RELEASED
                    ObservedAndroidAudioOutputProvider.PlayerFenceState.UNRESOLVED -> PlayerAndroidRetirementState.UNRESOLVED
                }
            }
        }
        @Synchronized override fun close() {
            if (mode == Mode.CLOSED) return
            mode = Mode.CLOSED
            try { target?.close() } finally { provider.release() }
        }
    }
}
