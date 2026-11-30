package dev.usbdac.player.digital

import android.content.Context
import android.media.AudioDeviceInfo
import android.os.Handler
import androidx.media3.common.AudioAttributes
import androidx.media3.common.AuxEffectInfo
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.audio.AudioOutput
import androidx.media3.exoplayer.audio.AudioOutputProvider
import androidx.media3.exoplayer.audio.AudioSink
import dev.usbdac.*
import dev.usbdac.media3.*
import dev.usbdac.player.AudioOutputPcmTarget
import dev.usbdac.player.DigitalConfigurationKey
import dev.usbdac.player.DigitalOutputLeaseBridge

/** The selected Android PCM endpoint; only its guarded provider may create the physical output. */
@UnstableApi
internal class SelectedDigitalPcmOutputSource(private val context: Context, private val device: AudioDeviceInfo,
    private val route: DigitalRouteSnapshot, private val confirmation: RouteConfirmation, private val generation: () -> Long,
    private val handler: Handler, private val bridge: DigitalOutputLeaseBridge, private val query: DigitalPcmCapabilityQuery,
    private val intent: DigitalPlaybackIntent, private val admissionCurrent: () -> Boolean,
    private val allowPcm16Conversion: Boolean, private val onChanged: () -> Unit, private val onFailure: (DigitalFailure) -> Unit,
    private val terminal: (String) -> Unit, private val onEvidence: (DigitalRouteEvidence) -> Unit,
    private val fixedPlan: DigitalPlaybackPlan? = null,
    private val onFrontStage: () -> Unit = {},
    private val onPcmOutput: (dev.usbdac.player.DigitalPcmOutputEvidence) -> Unit = {},
    private val preparationCurrent: () -> Boolean = admissionCurrent) : LayoutAwareOutputSource, PlayerPcmOutputConfiguration, PlayerPcmOriginOutputCapability {
    private data class Stage(val config: AudioSink.AudioSinkConfig, val layout: PcmLayoutDescriptor?,
        val numeric: PcmNumericDescriptor?, val key: DigitalConfigurationKey, val rawContinuation: Boolean = false)
    private var stage: Stage? = null
    private var rawContextNumeric: PcmNumericDescriptor? = null
    private var attributes = AudioAttributes.DEFAULT
    private var sessionId = 0
    private var preferred: AudioDeviceInfo? = device
    private var aux: AuxEffectInfo? = null
    private var playerId: PlayerId? = null
    private var gain = 1f
    private var listener: AudioSink.Listener? = null
    private var provider: DigitalAudioOutputProvider? = null
    private var target: AudioOutputPcmTarget? = null
    private var exposedOutput: PcmOutput? = null
    private var physicalFormat: WriteFormat? = null
    private var activeConversion = false
    private val retiredTargets = mutableListOf<AudioOutputPcmTarget>()
    private var output: AudioOutput? = null
    private var closed = false
    private var cleanupFailure: Throwable? = null
    private var outputConfig: AudioSink.AudioTrackConfig? = null
    @Volatile private var routeEvidence: DigitalRouteEvidence? = null

    override fun stage(config: AudioSink.AudioSinkConfig, producer: PcmLayoutDescriptor?, numeric: PcmNumericDescriptor?) {
        onFrontStage()
        check(!closed && admissionCurrent() && generation() == route.generation)
        rawContextNumeric = null
        val key = checkNotNull(bridge.configuring()) { "Selected PCM configuration lacks router ownership" }
        stage = Stage(config, producer, numeric, key)
    }
    internal fun prepareRaw(contract: dev.usbdac.player.PcmTargetContract): Pair<AudioSink.AudioSinkConfig, StreamRequest> {
        check(!closed && target == null && admissionCurrent() && generation() == route.generation)
        val output = contract.format
        require(output.sampleRate > 0 && output.channels in 1..8 && output.counterRateHz == output.sampleRate &&
            contract.targetNumeric.storageBits == output.subslotBytes * 8 &&
            contract.targetNumeric.floatingPoint == (output.encoding == StreamEncoding.PCM_FLOAT32))
        val encoding = when {
            output.encoding == StreamEncoding.PCM_FLOAT32 && output.subslotBytes == 4 -> C.ENCODING_PCM_FLOAT
            output.encoding == StreamEncoding.PCM && output.subslotBytes == 2 && output.validBits == 16 -> C.ENCODING_PCM_16BIT
            output.encoding == StreamEncoding.PCM && output.subslotBytes == 3 && output.validBits == 24 -> C.ENCODING_PCM_24BIT
            output.encoding == StreamEncoding.PCM && output.subslotBytes == 4 && output.validBits == 32 -> C.ENCODING_PCM_32BIT
            else -> throw IllegalArgumentException("PCM continuation geometry requires an unavailable repacker")
        }
        val channelMask = requireNotNull(mask(contract.processedLayout, output.channels))
        val request = StreamRequest(output.sampleRate, output.channels, output.validBits, output.encoding)
        val raw = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_RAW).setSampleRate(output.sampleRate)
            .setChannelCount(output.channels).setChannelMask(channelMask).setPcmEncoding(encoding).build()
        val audioConfig = AudioSink.AudioSinkConfig.Builder(raw).build()
        require(selectedEncoding(request, contract.processedLayout, null) == encoding)
        val processedLayout = contract.processedLayout
        if (processedLayout != null) {
            val canonical = requireNotNull(PcmLayouts.fromAndroidMask(channelMask, PcmLayoutEvidence.DECODER_CHANNEL_LAYOUT))
            require(processedLayout.orderedChannels.map { it.position } == canonical.orderedChannels.map { it.position }) {
                "PCM continuation requires an unavailable channel repacker"
            }
        }
        val queryConfig = AudioOutputProvider.FormatConfig.Builder(raw).setAudioAttributes(attributes).setPreferredDevice(preferred)
            .setAudioSessionId(sessionId).setVirtualDeviceId(C.INDEX_UNSET).setEnableOffload(false).setEnableTunneling(false)
            .setEnablePlaybackParameters(false).build()
        require(query.pcmSupport(queryConfig).supportLevel == AudioOutputProvider.FORMAT_SUPPORTED_DIRECTLY)
        val prospective = query.pcmOutputConfig(queryConfig)
        val frameBytes = Math.multiplyExact(output.subslotBytes, output.channels)
        require(prospective.encoding == encoding && prospective.sampleRate == output.sampleRate && prospective.channelMask == channelMask &&
            !prospective.isOffload && !prospective.isTunneling && prospective.virtualDeviceId == C.INDEX_UNSET &&
            prospective.bufferSize in frameBytes..(2 * 1024 * 1024) && prospective.bufferSize % frameBytes == 0)
        return audioConfig to request
    }
    internal fun stageRaw(config: AudioSink.AudioSinkConfig, layout: PcmLayoutDescriptor?, numeric: PcmNumericDescriptor?) {
        check(!closed && target == null && admissionCurrent())
        val key = checkNotNull(bridge.preparePcmConfiguration(config)) { "PCM continuation has no router configuration" }
        rawContextNumeric = numeric; stage = Stage(config, layout, null, key, rawContinuation = true)
    }
    internal fun rawTargetCurrent(candidate: PcmOutput): Boolean = !closed && target === candidate && admissionCurrent() &&
        generation() == route.generation && stage?.key?.let(bridge::isCurrentConfiguration) == true
    override fun setAudioAttributes(attributes: AudioAttributes) { this.attributes = attributes }
    override fun setAudioSessionId(id: Int) { require(id >= 0); sessionId = id }
    override fun setPreferredDevice(device: AudioDeviceInfo?) {
        if (device != null && DigitalDeviceIdentity.from(device) != route.requested) throw IllegalArgumentException("Selected PCM route changed")
        preferred = this.device
    }
    override fun setAuxEffectInfo(effect: AuxEffectInfo) { aux = effect }
    override fun setPlayerId(id: PlayerId) { playerId = id }
    override fun setListener(listener: AudioSink.Listener) { this.listener = listener }
    override fun setVolumeMultiplier(multiplier: Float) { require(multiplier.isFinite() && multiplier in 0f..1f); gain = multiplier; output?.setVolume(multiplier) }
    override fun takeLookAgain() = false
    override fun queryOriginOutput(format: Format, layout: PcmLayoutDescriptor?, numericKind: NativePcmNumericKind,
        validBits: Int?): PlayerPcmOriginAdmission {
        if (closed || !preparationCurrent() || generation() != route.generation || format.sampleMimeType != MimeTypes.AUDIO_RAW ||
            format.sampleRate !in 1..384000 || format.channelCount !in 1..8 ||
            layout != null && layout.orderedChannels.size != format.channelCount) return PlayerPcmOriginAdmission.UNAVAILABLE
        val width = when (numericKind) {
            NativePcmNumericKind.SIGNED_MSB_INT32 -> {
                if (format.pcmEncoding != C.ENCODING_PCM_32BIT || validBits != null && validBits !in 1..32)
                    return PlayerPcmOriginAdmission.UNAVAILABLE
                when (validBits ?: 32) { in 1..16 -> 16; in 17..24 -> 24; else -> 32 }
            }
            NativePcmNumericKind.IEEE_FLOAT32 -> {
                if (format.pcmEncoding != C.ENCODING_PCM_FLOAT || validBits != null) return PlayerPcmOriginAdmission.UNAVAILABLE
                32
            }
        }
        val request = StreamRequest(format.sampleRate, format.channelCount, width,
            if (numericKind == NativePcmNumericKind.IEEE_FLOAT32) StreamEncoding.PCM_FLOAT32 else StreamEncoding.PCM)
        val exactWidths = if (numericKind == NativePcmNumericKind.SIGNED_MSB_INT32 && layout != null)
            listOf(32, 24, 16).filter { it >= width } else listOf(32)
        val actualWidths = if (numericKind == NativePcmNumericKind.SIGNED_MSB_INT32 && layout == null) listOf(width) else exactWidths
        return if (actualWidths.any { selectedEncoding(request.copy(bitDepth = it), layout, null) != null } || conversionAvailable(request, layout))
            PlayerPcmOriginAdmission.AVAILABLE else PlayerPcmOriginAdmission.UNAVAILABLE
    }
    private fun mask(layout: PcmLayoutDescriptor?, channels: Int): Int? = layout?.let(PcmLayouts::androidMask) ?: when (channels) {
        1 -> android.media.AudioFormat.CHANNEL_OUT_MONO; 2 -> android.media.AudioFormat.CHANNEL_OUT_STEREO; else -> null
    }
    private fun candidates(request: StreamRequest, numeric: PcmNumericDescriptor?): List<Int> = when (request.encoding) {
        StreamEncoding.PCM_FLOAT32 -> listOf(C.ENCODING_PCM_FLOAT)
        StreamEncoding.PCM -> if (numeric?.kind == NativePcmNumericKind.SIGNED_MSB_INT32) {
            val bits = numeric.validBits
            buildList {
                add(C.ENCODING_PCM_32BIT)
                if (bits != null && bits <= 24) add(C.ENCODING_PCM_24BIT)
                if (bits != null && bits <= 16) add(C.ENCODING_PCM_16BIT)
            }
        } else when (request.bitDepth) { 16 -> listOf(C.ENCODING_PCM_16BIT); 24 -> listOf(C.ENCODING_PCM_24BIT); 32 -> listOf(C.ENCODING_PCM_32BIT); else -> emptyList() }
        else -> emptyList()
    }
    private fun selectedEncoding(request: StreamRequest, layout: PcmLayoutDescriptor?, numeric: PcmNumericDescriptor?): Int? {
        val mask = mask(layout, request.channels) ?: return null
        val possible = if (layout == null) candidates(request, null) else candidates(request, numeric)
        return possible.firstOrNull { encoding ->
            (fixedPlan == null || fixedPlan.transport == DigitalTransport.PLATFORM_PCM && fixedPlan.encoding == encoding &&
                fixedPlan.sampleRate == request.sampleRate && fixedPlan.channelMask == mask) && route.profiles.any { it.encapsulationType == 0 && it.proves(encoding, request.sampleRate, mask) }
        }
    }
    private fun conversionAvailable(request: StreamRequest, layout: PcmLayoutDescriptor?): Boolean {
        val channelMask = mask(layout, request.channels) ?: return false
        return allowPcm16Conversion && request.encoding in setOf(StreamEncoding.PCM, StreamEncoding.PCM_FLOAT32) &&
            (fixedPlan == null || fixedPlan.encoding == C.ENCODING_PCM_16BIT && fixedPlan.sampleRate == request.sampleRate && fixedPlan.channelMask == channelMask) &&
            route.profiles.any { it.encapsulationType == 0 && it.proves(C.ENCODING_PCM_16BIT, request.sampleRate, channelMask) }
    }
    override fun formatSupport(request: StreamRequest): OutputSupport {
        val encoding = selectedEncoding(request, null, null)
        val conversion = encoding == null && conversionAvailable(request, null)
        return OutputSupport(if (encoding != null) OutputFormatSupport.DIRECT else if (conversion) OutputFormatSupport.WITH_TRANSCODING else OutputFormatSupport.UNSUPPORTED, request,
            reason = if (conversion) "Explicit PCM16 conversion" else if (encoding == null) "Selected digital PCM profile unavailable" else "Exact selected digital PCM tuple")
    }
    override fun layoutSupport(request: PcmLayoutRequest): PcmLayoutSupport = when {
        selectedEncoding(request.request, request.layout, request.numeric) != null -> PcmLayoutSupport.EXACT_CACHED
        conversionAvailable(request.request, request.layout) -> PcmLayoutSupport.EXACT_PENDING_NEGOTIATION
        else -> PcmLayoutSupport.UNSUPPORTED
    }
    override fun layoutSupportAtBoundary(request: PcmLayoutRequest, allowWidening: Boolean): PcmLayoutSupport {
        val exact = layoutSupport(request)
        if (exact != PcmLayoutSupport.UNSUPPORTED || !allowWidening || request.numeric != null || request.request.encoding != StreamEncoding.PCM) return exact
        val channelMask = mask(request.layout, request.request.channels) ?: return PcmLayoutSupport.UNSUPPORTED
        val widths = listOf(C.ENCODING_PCM_16BIT to 16, C.ENCODING_PCM_24BIT to 24, C.ENCODING_PCM_32BIT to 32)
        return if (widths.any { (encoding, bits) -> bits >= request.request.bitDepth &&
            (fixedPlan == null || fixedPlan.encoding == encoding && fixedPlan.sampleRate == request.request.sampleRate && fixedPlan.channelMask == channelMask) &&
            route.profiles.any { it.encapsulationType == 0 && it.proves(encoding, request.request.sampleRate, channelMask) } })
            PcmLayoutSupport.EXACT_PENDING_NEGOTIATION else PcmLayoutSupport.UNSUPPORTED
    }
    override fun open(request: StreamRequest): OpenedOutput = openInternal(request, null, stage?.numeric).first
    override fun openLayout(request: PcmLayoutRequest): LayoutOpenedOutput {
        val (opened, canonical) = openInternal(request.request, request.layout, request.numeric)
        val wire = checkNotNull(canonical)
        val map = wire.orderedChannels.map { lane -> request.layout.orderedChannels.indexOfFirst { it.position == lane.position } }
        require(map.none { it < 0 } && map.toSet().size == map.size)
        val receiptKey = checkNotNull(stage).key
        val receipt = AndroidPcmLayoutReceipt(opened.output, request.request, request.numeric, checkNotNull(physicalFormat),
            receiptKey, activeConversion, wire, map) { token ->
            token === receiptKey && stage?.key === receiptKey && !closed && admissionCurrent() && generation() == route.generation &&
                bridge.isCurrentConfiguration(receiptKey) && exposedOutput === opened.output && target != null
        }
        return LayoutOpenedOutput(opened, wire, map).bindAndroidReceipt(receipt)
    }
    private fun openInternal(request: StreamRequest, layout: PcmLayoutDescriptor?, numeric: PcmNumericDescriptor?): Pair<OpenedOutput, PcmLayoutDescriptor?> {
        check(!closed && target == null && admissionCurrent() && generation() == route.generation)
        check(provider == null || provider?.retirementProved() == true && retiredTargets.all { it.retirementProved() }) { "Previous digital PCM output retirement unresolved" }
        if (provider != null) { provider = null; retiredTargets.clear() }
        val staged = checkNotNull(stage); check(bridge.isCurrentConfiguration(staged.key))
        check(staged.numeric == numeric && staged.layout == layout)
        val channelMask = requireNotNull(mask(layout, request.channels))
        val exact = selectedEncoding(request, layout, numeric)
        val converting = exact == null && conversionAvailable(request, layout)
        val encoding = exact ?: if (converting) C.ENCODING_PCM_16BIT else throw IllegalStateException("Selected digital PCM tuple unavailable")
        val bytes = when (encoding) { C.ENCODING_PCM_16BIT -> 2; C.ENCODING_PCM_24BIT -> 3; C.ENCODING_PCM_32BIT, C.ENCODING_PCM_FLOAT -> 4; else -> error("unsupported PCM encoding") }
        val bits = bytes * 8
        val format = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_RAW).setSampleRate(request.sampleRate)
            .setChannelCount(request.channels).setChannelMask(channelMask).setPcmEncoding(encoding).build()
        val config = AudioOutputProvider.FormatConfig.Builder(format).setAudioAttributes(attributes).setPreferredDevice(preferred)
            .setAudioSessionId(sessionId).setVirtualDeviceId(C.INDEX_UNSET).setEnableOffload(false).setEnableTunneling(false)
            .setEnablePlaybackParameters(false).setPreferredBufferSize(staged.config.preferredBufferSizeOverride).build()
        check(query.pcmSupport(config).supportLevel == AudioOutputProvider.FORMAT_SUPPORTED_DIRECTLY)
        val plan = DigitalPlaybackPlan(route.generation, route, confirmation, DigitalTransport.PLATFORM_PCM,
            encoding, request.sampleRate, channelMask, MimeTypes.AUDIO_RAW)
        val adapted = object : DigitalLeaseBridge {
            override fun acquire(planGeneration: Long, openToken: Long) = bridge.acquire(planGeneration, openToken)
            override fun isRetiring(planGeneration: Long) = bridge.isRetiring(planGeneration)
            override fun isRetiring(planGeneration: Long, openToken: Long) = bridge.isRetiring(planGeneration, openToken)
            override fun beginRetirement(planGeneration: Long, openToken: Long) = bridge.beginRetirement(planGeneration, openToken)
            override fun onReleased(planGeneration: Long, openToken: Long) = bridge.onReleased(planGeneration, openToken)
            override fun abandonUnopened(planGeneration: Long, openToken: Long) = bridge.abandonUnopened(planGeneration, openToken)
            override fun isCurrent(planGeneration: Long, openToken: Long) = bridge.isCurrent(planGeneration, openToken)
        }
        val owned = DigitalAudioOutputProvider(context, device, plan, DigitalLease(adapted), generation, handler, intent, onChanged,
            { failure -> terminal(failure.name); onFailure(failure) }, { evidence ->
                if (evidence.generation == route.generation && evidence.requested == route.requested) routeEvidence = evidence
                onEvidence(evidence)
            }, configurationBridge = bridge, admissionCurrent = admissionCurrent)
        provider = owned
        owned.bindPreparedConfiguration(staged.key)
        val physicalConfig = owned.getOutputConfig(config)
        val frameBytes = Math.multiplyExact(bytes, request.channels)
        require(physicalConfig.encoding == encoding && physicalConfig.sampleRate == request.sampleRate && physicalConfig.channelMask == channelMask &&
            !physicalConfig.isOffload && !physicalConfig.isTunneling && physicalConfig.virtualDeviceId == C.INDEX_UNSET &&
            physicalConfig.bufferSize in frameBytes..(2 * 1024 * 1024) && physicalConfig.bufferSize % frameBytes == 0)
        val guarded = owned.getAudioOutput(physicalConfig)
        output = guarded
        try {
        val receipt = checkNotNull(owned.pcmPhysicalReceipt(guarded, staged.key, admissionCurrent) { write ->
            write.sampleRate == request.sampleRate && write.frameBytes == frameBytes && write.numeric == (rawContextNumeric ?: numeric) &&
                (layout == null || write.processedLayout?.orderedChannels?.map { it.position } ==
                    PcmLayouts.fromAndroidMask(channelMask, PcmLayoutEvidence.DECODER_CHANNEL_LAYOUT)?.orderedChannels?.map { it.position })
        })
        val outFormat = WriteFormat(request.sampleRate, request.channels, bytes, bits, request.sampleRate,
            if (encoding == C.ENCODING_PCM_FLOAT) StreamEncoding.PCM_FLOAT32 else StreamEncoding.PCM)
        val actual = AudioOutputPcmTarget(guarded, outFormat, receipt) { }
        target = actual; physicalFormat = outFormat; activeConversion = converting
        val inputEncoding = staged.config.format.pcmEncoding
        val inputBytes = when (inputEncoding) { C.ENCODING_PCM_16BIT -> 2; C.ENCODING_PCM_24BIT -> 3; C.ENCODING_PCM_32BIT, C.ENCODING_PCM_FLOAT -> 4; else -> error("unsupported source PCM encoding") }
        val sourceFormat = if (!converting) outFormat else WriteFormat(request.sampleRate, request.channels, inputBytes,
            request.bitDepth, request.sampleRate, request.encoding)
        val exposed: PcmOutput = if (!converting) actual else {
            val sourceLayout = numeric?.sdkSourceLayout ?: when (inputEncoding) {
                C.ENCODING_PCM_16BIT -> PcmLayout.PCM_16; C.ENCODING_PCM_24BIT -> PcmLayout.PCM_24_PACKED
                C.ENCODING_PCM_32BIT -> PcmLayout.PCM_32; C.ENCODING_PCM_FLOAT -> PcmLayout.FLOAT_32
                else -> error("unsupported source PCM encoding")
            }
            val conversion = ConversionPlan.forPlayer(request, outFormat, ConversionOptions(headroomDb = 0.0, sourceLayout = sourceLayout))
            check(conversion.kind == ConversionKind.LOSSY && conversion.sourceSampleRate == conversion.targetSampleRate &&
                conversion.sourceChannels == conversion.targetChannels)
            val converter = PcmConverter.createForPlayer(conversion)
            val convertingOutput = try { ConvertingOutput(actual, converter, true) }
                catch (failure: Throwable) { converter.close(); throw failure }
            SelectedDigitalConvertedPcmOutput(convertingOutput, actual, outFormat) {
                !closed && admissionCurrent() && generation() == route.generation && bridge.isCurrentConfiguration(staged.key) && target === actual
            }
        }
        exposedOutput = exposed
        playerId?.let(guarded::setPlayerId)
        aux?.let { guarded.attachAuxEffect(it.effectId); guarded.setAuxEffectSendLevel(it.sendLevel) }
        guarded.setVolume(gain)
        if (intent.isPlaying()) actual.play()
        val trackConfig = AudioSink.AudioTrackConfig(encoding, request.sampleRate, channelMask, false, false, physicalConfig.bufferSize)
        outputConfig = trackConfig
        listener?.onAudioTrackInitialized(trackConfig); listener?.onAudioSessionIdChanged(guarded.audioSessionId)
        if (bridge.isCurrentConfiguration(staged.key)) onPcmOutput(dev.usbdac.player.DigitalPcmOutputEvidence(staged.key, staged.config.format.pcmEncoding, encoding))
        val canonical = layout?.let { producer ->
            PcmLayouts.fromAndroidMask(channelMask, PcmLayoutEvidence.DECODER_CHANNEL_LAYOUT)?.let {
                PcmLayoutDescriptor(it.orderedChannels, PcmLayoutEvidence.SUPPLIED_OUTPUT, producer.descriptorRevision)
            }
        }
        return OpenedOutput(exposed, sourceFormat, request) to canonical
        } catch (failure: Throwable) {
            val oldTarget = target
            try { if (exposedOutput != null) exposedOutput?.close() else if (oldTarget != null) oldTarget.close() else guarded.release() } catch (cleanup: Throwable) { remember(cleanup); failure.addSuppressed(cleanup) }
            if (oldTarget != null) retiredTargets.add(oldTarget)
            try { owned.release() } catch (cleanup: Throwable) { remember(cleanup); failure.addSuppressed(cleanup) }
            target = null; exposedOutput = null; physicalFormat = null; activeConversion = false; output = null
            throw failure
        }
    }
    private fun remember(failure: Throwable) { if (cleanupFailure == null) cleanupFailure = failure else cleanupFailure?.addSuppressed(failure) }
    override fun close(output: OpenedOutput) {
        val old = checkNotNull(target); check(output.output === exposedOutput)
        var failure: Throwable? = null
        try { output.output.close() } catch (error: Throwable) { remember(error); failure = error }
        retiredTargets.add(old)
        try { provider?.release() } catch (error: Throwable) { remember(error); if (failure == null) failure = error else failure.addSuppressed(error) }
        target = null; exposedOutput = null; physicalFormat = null; activeConversion = false; this.output = null
        failure?.let { throw it }
    }
    fun close() { if (!closed) {
        closed = true; val old = target; val exposed = exposedOutput
        var failure: Throwable? = null
        try { if (exposed != null) exposed.close() else old?.close() } catch (error: Throwable) { remember(error); failure = error }
        if (old != null) retiredTargets.add(old)
        try { provider?.release() } catch (error: Throwable) { remember(error); if (failure == null) failure = error else failure.addSuppressed(error) }
        target = null; exposedOutput = null; physicalFormat = null; activeConversion = false; output = null
        failure?.let { throw it }
    } }
    fun retirementProved() = closed && cleanupFailure == null && retiredTargets.all { it.retirementProved() } && (provider?.retirementProved() ?: true)
    fun currentEvidence(): dev.usbdac.player.PcmTargetEvidence? {
        if (closed || !admissionCurrent() || stage?.key?.let(bridge::isCurrentConfiguration) != true) return null
        val snapshot = target?.snapshot() ?: return null
        val actual = physicalFormat ?: return null
        val evidence = routeEvidence?.takeIf { it.generation == route.generation && it.requested == route.requested }
        val observed = evidence?.let { it.confirmed && it.observed == route.requested && it.failure == null } == true
        return dev.usbdac.player.PcmTargetEvidence(snapshot.diagnosticEpoch, observed, actual,
            if (observed) dev.usbdac.player.ConfiguredActualOutput.SELECTED_DIGITAL else null,
            dev.usbdac.player.ConfiguredFrameDomain.ANDROID, snapshot.presentedFrames != null)
    }
    fun captureSignalFacts(visit: Long, selectionRevision: Long): dev.usbdac.player.ConfiguredSignalPhysicalFacts? {
        if (closed || !admissionCurrent()) return null
        val staged = stage ?: return null
        if (!bridge.isCurrentConfiguration(staged.key)) return null
        val snapshot = target?.snapshot()
        val transform = (exposedOutput as? SelectedDigitalConvertedPcmOutput)?.progress()
        val evidence = routeEvidence?.takeIf { it.generation == route.generation && it.requested == route.requested }
        val observed = evidence?.let { it.confirmed && it.observed == route.requested && it.failure == null }
        return dev.usbdac.player.ConfiguredSignalPhysicalFacts(visit, selectionRevision, staged.key.revisionForReport(),
            if (staged.rawContinuation) rawContextNumeric else staged.numeric, null, exposedOutput?.let { physicalFormat }, physicalFormat,
            if (observed == true && snapshot != null) dev.usbdac.player.ConfiguredActualOutput.SELECTED_DIGITAL else null,
            if (snapshot != null) dev.usbdac.player.ConfiguredFrameDomain.ANDROID else null,
            snapshot?.diagnosticEpoch, if (snapshot?.presentedFrames != null) false else null, transform, emptyList(), emptyList(),
            observed, null, if (staged.rawContinuation) null else staged.config.format, snapshot?.acceptedFrames?.takeIf { snapshot.acceptanceCertain },
            snapshot?.presentedFrames?.takeIf { snapshot.acceptanceCertain },
            if (transform == null) snapshot?.pendingFrames else transform.pendingWireFrames.toLong(),
            when { activeConversion -> dev.usbdac.player.ConfiguredProcessing.LOSSY_CONVERSION
                staged.numeric != null && physicalFormat != null && staged.config.format.pcmEncoding != when (physicalFormat?.encoding) {
                    StreamEncoding.PCM_FLOAT32 -> C.ENCODING_PCM_FLOAT
                    StreamEncoding.PCM -> when (physicalFormat?.subslotBytes) { 2 -> C.ENCODING_PCM_16BIT; 3 -> C.ENCODING_PCM_24BIT; 4 -> C.ENCODING_PCM_32BIT; else -> -1 }
                    else -> -1
                } -> dev.usbdac.player.ConfiguredProcessing.BIT_EXACT_REPACK
                else -> null }, if (snapshot != null) dev.usbdac.player.ConfiguredPayload.DECODED_CHANNEL_PCM else null)
    }
}
