package dev.usbdac.player.digital

import android.content.Context
import android.media.AudioDeviceInfo
import android.os.Handler
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import dev.usbdac.PlayerPcmWriteReceipt
import dev.usbdac.media3.PcmLayoutRequest
import dev.usbdac.media3.PcmTargetContextIssuer
import dev.usbdac.media3.UsbDacAudioSink
import dev.usbdac.player.*

/** One selected PCM occurrence; one endpoint owns both sink-front and raw continuation. */
@UnstableApi
class DeferredDigitalPcmPlaybackComponent(
    private val appContext: Context, private val device: AudioDeviceInfo, private val route: DigitalRouteSnapshot,
    private val confirmation: RouteConfirmation, private val generation: () -> Long,
    private val handler: Handler, private val query: ConfiguredDigitalCapabilityCoordinator, private val admissionCurrent: () -> Boolean,
    private val allowPcm16Conversion: Boolean, private val onChanged: () -> Unit,
    private val onFailure: (DigitalFailure) -> Unit, private val onEvidence: (DigitalRouteEvidence) -> Unit,
) : DigitalPlaybackComponent, ConfiguredPcmBridgeBinding, ConfiguredPcmContinuationEndpointProvider {
    private enum class Mode { UNDECIDED, SINK_FRONT, PREPARED, RAW, CLOSED }
    private val intent = DigitalPlaybackIntent()
    private var bridge: DigitalOutputLeaseBridge? = null
    private var terminal: (String) -> Unit = {}
    private var source: SelectedDigitalPcmOutputSource? = null
    private var endpoint: Endpoint? = null
    private var closed = false
    private var closedAtMs: Long? = null
    private var mode = Mode.UNDECIDED
    private var retiredCallback: (() -> Unit)? = null
    private val retirementPoll = object : Runnable {
        override fun run() {
            val callback = synchronized(this@DeferredDigitalPcmPlaybackComponent) {
                if (retirementProved()) retiredCallback.also { retiredCallback = null } else null
            }
            if (callback != null) callback() else synchronized(this@DeferredDigitalPcmPlaybackComponent) {
                if (closed && retiredCallback != null) handler.postDelayed(this, 250)
            }
        }
    }
    @Synchronized fun retirementProved() = closed && (source?.retirementProved() ?: true)
    @Synchronized fun onRetirementProved(callback: () -> Unit) { check(retiredCallback == null); retiredCallback = callback; if (closed) handler.post(retirementPoll) }
    @Synchronized override fun close() { if (!closed) {
        closed = true; closedAtMs = android.os.SystemClock.elapsedRealtime(); mode = Mode.CLOSED; intent.setPlaying(false)
        try { source?.close() } finally { if (retiredCallback != null) handler.post(retirementPoll) }
    } }
    override fun setPlayWhenReady(playing: Boolean) { intent.setPlaying(playing) }
    override fun createRenderer(context: Context, selector: MediaCodecSelector, handler: Handler,
        listener: AudioRendererEventListener, sink: AudioSink): Renderer =
        ClockedMediaCodecAudioRenderer(context, selector, false, handler, listener, sink, RendererClockObserver { })
    @Synchronized override fun bindPcmBridge(bridge: DigitalOutputLeaseBridge, onUnavailable: () -> Unit,
        onTerminalFailure: (String) -> Unit) {
        check(!closed && this.bridge == null); this.bridge = bridge; terminal = onTerminalFailure
    }
    private fun makeSource(lease: DigitalOutputLeaseBridge, outputCurrent: () -> Boolean = admissionCurrent,
        preparationCurrent: () -> Boolean = admissionCurrent): SelectedDigitalPcmOutputSource {
        check(!closed && source == null && admissionCurrent() && generation() == route.generation)
        return SelectedDigitalPcmOutputSource(appContext, device, route, confirmation, generation, handler,
            lease, query, intent, outputCurrent, allowPcm16Conversion, onChanged, onFailure, terminal, onEvidence,
            onFrontStage = { synchronized(this) { check(mode == Mode.UNDECIDED || mode == Mode.SINK_FRONT); mode = Mode.SINK_FRONT } },
            preparationCurrent = preparationCurrent)
            .also { source = it }
    }
    @Synchronized override fun createSink(context: Context, lease: DigitalOutputLeaseBridge, onUnavailable: () -> Unit,
        onTerminalFailure: (String) -> Unit): AudioSink {
        if (bridge == null) { bridge = lease; terminal = onTerminalFailure } else check(bridge === lease)
        return UsbDacAudioSink(makeSource(lease))
    }
    override fun pcmEndpointFactory(): PcmContinuationEndpointFactory = PcmContinuationEndpointFactory { binding ->
        synchronized(this) {
            check(endpoint == null && binding.isPreparationCurrent())
            val selected = makeSource(checkNotNull(bridge), { admissionCurrent() && binding.isCurrent() },
                { admissionCurrent() && binding.isPreparationCurrent() })
            Endpoint(binding, selected, UsbDacAudioSink(selected)).also { endpoint = it }
        }
    }
    private inner class Endpoint(private val binding: PcmEndpointBinding, private val selected: SelectedDigitalPcmOutputSource,
        override val audioSink: AudioSink) : PcmContinuationEndpoint {
        private inner class Prepared(val contract: PcmTargetContract, val config: AudioSink.AudioSinkConfig,
            val request: dev.usbdac.StreamRequest) : PcmTargetPreparation { var consumed = false }
        private var prepared: Prepared? = null
        private var output: dev.usbdac.media3.OpenedOutput? = null
        private var revision = -1L
        override fun prepareTarget(contract: PcmTargetContract): PcmTargetPreparation = synchronized(this@DeferredDigitalPcmPlaybackComponent) {
            check(!closed && mode == Mode.UNDECIDED && binding.isCurrent())
            val (config, request) = selected.prepareRaw(contract)
            mode = Mode.PREPARED
            Prepared(contract, config, request).also { prepared = it }
        }
        override fun commitTarget(prepared: PcmTargetPreparation, usbReleased: PlayerPhysicalRetirement): BoundPcmTarget = synchronized(this@DeferredDigitalPcmPlaybackComponent) {
            val item = prepared as? Prepared ?: error("Foreign PCM preparation")
            check(!closed && mode == Mode.PREPARED && this.prepared === item && !item.consumed && binding.isCurrent() && usbReleased.isReleased())
            item.consumed = true
            val config = item.config.buildUpon().setMediaPeriodId(binding.period).build()
            selected.stageRaw(config, item.contract.processedLayout, item.contract.sourceNumeric)
            val layout = item.contract.processedLayout
            val opened = if (layout == null) selected.open(item.request)
                else selected.openLayout(PcmLayoutRequest(item.request, layout)).output
            if (opened.format != item.contract.format) { selected.close(opened); error("PCM continuation target geometry changed") }
            output = opened; mode = Mode.RAW
            val target = opened.output as? AudioOutputPcmTarget ?: error("PCM target lacks physical receipt")
            val epoch = Any()
            val issuer = PcmTargetContextIssuer(item.contract.anchorUs, item.contract.globalGeneratedFrame, epoch,
                item.contract.occurrence, item.contract.sourceNumeric, item.contract.processedLayout) {
                !closed && mode == Mode.RAW && binding.isCurrent() && selected.rawTargetCurrent(opened.output)
            }
            BoundPcmTarget(opened.output, opened.format, checkNotNull(selected.currentEvidence()),
                { !closed && mode == Mode.RAW && binding.isCurrent() && selected.rawTargetCurrent(opened.output) },
                { buffer, block -> issuer.bind(target, buffer, block) }, { target.lastPlayerPhysicalWrite()?.let { PlayerPcmWriteReceipt(it.acceptedBytes, it.acceptanceCertain) } })
        }
        override fun setIntent(intent: PcmEndpointIntent): Unit = synchronized(this@DeferredDigitalPcmPlaybackComponent) {
            check(intent.revision > revision && !closed); revision = intent.revision
            this@DeferredDigitalPcmPlaybackComponent.intent.setPlaying(intent.playing)
            selected.setVolumeMultiplier(intent.gain)
            output?.output?.let { if (intent.playing) it.play() else it.pause() }
            Unit
        }
        override fun currentEvidence(): PcmTargetEvidence? = if (binding.isCurrent()) selected.currentEvidence() else null
        override fun captureSignalFacts(visit: Long, selectionRevision: Long): ConfiguredSignalPhysicalFacts? =
            if (binding.isCurrent()) selected.captureSignalFacts(visit, selectionRevision) else null
        override fun retirement(): PlayerAndroidRetirement = PlayerAndroidRetirement {
            synchronized(this@DeferredDigitalPcmPlaybackComponent) {
                if (!closed) PlayerAndroidRetirementState.PENDING
                else if (selected.retirementProved()) PlayerAndroidRetirementState.RELEASED
                else if (android.os.SystemClock.elapsedRealtime() - checkNotNull(closedAtMs) < 5000) PlayerAndroidRetirementState.PENDING
                else PlayerAndroidRetirementState.UNRESOLVED
            }
        }
        override fun close() { this@DeferredDigitalPcmPlaybackComponent.close() }
    }
}
