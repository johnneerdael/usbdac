package dev.usbdac.player.digital

import android.content.Context
import android.media.AudioDeviceInfo
import android.os.Handler
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import dev.usbdac.player.DigitalOutputLeaseBridge
import dev.usbdac.player.DigitalPlaybackComponent
import dev.usbdac.player.PerItemDigitalRouting

/** One explicit digital plan, composed into the existing configured player and router lease. */
@UnstableApi
class DigitalPlaybackSession(
    private val device: AudioDeviceInfo,
    val plan: DigitalPlaybackPlan,
    private val generation: () -> Long,
    private val handler: Handler,
    private val onOutputChanged: () -> Unit,
    private val onFailure: (DigitalFailure) -> Unit,
    private val clock: RendererClockObserver,
    private val onEvidence: (DigitalRouteEvidence) -> Unit = {},
    private val admissionCurrent: () -> Boolean = { true },
) : DigitalPlaybackComponent, PerItemDigitalRouting {
    constructor(device: AudioDeviceInfo, plan: DigitalPlaybackPlan, generation: () -> Long, handler: Handler,
        onOutputChanged: () -> Unit, onFailure: (DigitalFailure) -> Unit, clock: RendererClockObserver,
        onEvidence: (DigitalRouteEvidence) -> Unit) : this(device, plan, generation, handler, onOutputChanged, onFailure, clock, onEvidence, { true })
    override val supportsMixedPcmRouting: Boolean get() = plan.transport != DigitalTransport.CUSTOM_IEC
    override val ownsPcm: Boolean get() = plan.transport == DigitalTransport.PLATFORM_PCM
    @Volatile private var pcmEvidence: ((dev.usbdac.player.DigitalPcmOutputEvidence) -> Unit)? = null
    override fun setPcmOutputEvidenceListener(listener: ((dev.usbdac.player.DigitalPcmOutputEvidence) -> Unit)?) { pcmEvidence = listener }
    init { require(plan.transport != DigitalTransport.CUSTOM_IEC) { "IEC requires its dedicated authorized component" } }
    val intent = DigitalPlaybackIntent()
    override fun isEncodedCandidate(format: androidx.media3.common.Format): Boolean {
        if(plan.transport != DigitalTransport.PLATFORM_ENCODED)return false
        // Route all related coded candidates to the strict sink, including adaptive
        // mismatches, so a changed stream cannot silently fall back to decoding.
        return isDigitalCodedCandidate(format.sampleMimeType)
    }
    private var provider: DigitalAudioOutputProvider? = null
    private var pcmSource: SelectedDigitalPcmOutputSource? = null
    private var pcmQuery: androidx.media3.exoplayer.audio.AudioTrackAudioOutputProvider? = null
    private var pcmQueryReleased = false
    private var pcmQueryReleaseFailure: Throwable? = null
    private var closed = false
    private var retirementListener: (() -> Unit)? = null
    private val retirementPoll = object : Runnable {
        override fun run() {
            val callback = synchronized(this@DigitalPlaybackSession) {
                if (retirementProved()) retirementListener.also { retirementListener = null } else null
            }
            if (callback != null) callback()
            else synchronized(this@DigitalPlaybackSession) {
                if (closed && retirementListener != null) handler.postDelayed(this, 250)
            }
        }
    }
    @Synchronized fun onRetirementProved(callback: () -> Unit) {
        check(retirementListener == null)
        retirementListener = callback
        if (closed) handler.post(retirementPoll)
    }
    @Synchronized override fun createSink(context: Context, lease: DigitalOutputLeaseBridge, onUnavailable: () -> Unit,
        onTerminalFailure: (String) -> Unit): AudioSink {
        check(provider == null && pcmSource == null && !closed) { "Digital session already used" }
        check(admissionCurrent() && generation() == plan.generation) { "Digital plan or admission expired" }
        if (plan.transport == DigitalTransport.PLATFORM_PCM) {
            val stock = androidx.media3.exoplayer.audio.AudioTrackAudioOutputProvider.Builder(context).build()
            pcmQuery = stock
            val query = object : DigitalPcmCapabilityQuery {
                override fun pcmSupport(config: androidx.media3.exoplayer.audio.AudioOutputProvider.FormatConfig) = stock.getFormatSupport(config)
                override fun pcmOutputConfig(config: androidx.media3.exoplayer.audio.AudioOutputProvider.FormatConfig) = stock.getOutputConfig(config)
            }
            val selected = SelectedDigitalPcmOutputSource(context, device, plan.route, plan.confirmation, generation, handler,
                lease, query, intent, admissionCurrent, plan.allowPcm16Conversion, onOutputChanged, onFailure,
                onTerminalFailure, onEvidence, fixedPlan = plan, onPcmOutput = { evidence ->
                    if (lease.isCurrentConfiguration(evidence.configuration)) pcmEvidence?.invoke(evidence)
                })
            pcmSource = selected
            return dev.usbdac.media3.UsbDacAudioSink(selected)
        }
        val bridge = object : DigitalLeaseBridge {
            override fun acquire(planGeneration: Long, openToken: Long) = lease.acquire(planGeneration, openToken)
            override fun isRetiring(planGeneration: Long) = lease.isRetiring(planGeneration)
            override fun isRetiring(planGeneration: Long, openToken: Long) = lease.isRetiring(planGeneration, openToken)
            override fun beginRetirement(planGeneration: Long, openToken: Long) = lease.beginRetirement(planGeneration, openToken)
            override fun onReleased(planGeneration: Long, openToken: Long) = lease.onReleased(planGeneration, openToken)
            override fun abandonUnopened(planGeneration: Long, openToken: Long) = lease.abandonUnopened(planGeneration, openToken)
            override fun isCurrent(planGeneration: Long, openToken: Long) = lease.isCurrent(planGeneration, openToken)
        }
        val output = DigitalAudioOutputProvider(context, device, plan, DigitalLease(bridge), generation, handler, intent, onOutputChanged, { failure ->
            onTerminalFailure(failure.name)
            onFailure(failure)
        }, onEvidence, configurationBridge = lease, admissionCurrent = admissionCurrent, onPcmOutput = { evidence ->
            if (lease.isCurrentConfiguration(evidence.configuration)) pcmEvidence?.invoke(evidence)
        })
        provider = output
        val sink = DefaultAudioSink.Builder(context).setAudioOutputProvider(output)
            .setEnableFloatOutput(false).setEnableAudioTrackPlaybackParams(false).build()
        sink.setPreferredDevice(device)
        return DigitalPolicyAudioSink(sink, plan, { output.failPlan(it) }, admissionCurrent, onUnavailable)
    }
    override fun createRenderer(context: Context, selector: MediaCodecSelector, handler: Handler,
        listener: AudioRendererEventListener, sink: AudioSink): Renderer =
        ClockedMediaCodecAudioRenderer(context, selector, false, handler, listener, sink, clock, plan.transport == DigitalTransport.PLATFORM_ENCODED)
    override fun setPlayWhenReady(playing: Boolean) { intent.setPlaying(playing) }
    /** A close call is not proof: the exact outputs and provider must settle first. */
    @Synchronized fun retirementProved(): Boolean = closed && (provider?.retirementProved() ?: true) &&
        (pcmSource?.retirementProved() ?: true) && (pcmQuery == null || pcmQueryReleased && pcmQueryReleaseFailure == null && pcmQuery?.hasPendingReleases() != true)
    @Synchronized override fun close() {
        if (closed) return
        closed = true; pcmEvidence = null; intent.setPlaying(false)
        var first: Throwable? = null
        fun record(failure: Throwable) { if (first == null) first = failure else first?.addSuppressed(failure) }
        try { pcmSource?.close() } catch (failure: Throwable) { record(failure) }
        try { provider?.release() } catch (failure: Throwable) { record(failure) }
        try { pcmQuery?.release(); pcmQueryReleased = true }
        catch (failure: Throwable) { pcmQueryReleaseFailure = failure; record(failure) }
        if (retirementListener != null) handler.post(retirementPoll)
        first?.let { throw it }
    }
}
