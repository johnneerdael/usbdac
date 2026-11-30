package dev.usbdac.player.iec

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.os.Handler
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import dev.usbdac.player.*
import dev.usbdac.player.digital.*

/** Explicit IEC assembly; construction is inert until core authority and a qualified AU exist. */
@UnstableApi
class IecPlaybackComponent(
    override val iecRequest: IecRequest,
    private val plan: DigitalPlaybackPlan,
    private val device: AudioDeviceInfo?,
    private val attributes: AudioAttributes,
    private val callbackHandler: Handler,
    private val routeGeneration: () -> Long,
    private val onFailure: (DigitalFailure) -> Unit = {},
    private val onEvidence: (DigitalRouteEvidence) -> Unit = {},
    private val virtualControl: IecVirtualControl? = null,
    val audit: IecFactoryAudit = IecFactoryAudit(),
) : ConfiguredIecRetirementComponent {
    private var authorization: IecAuthorization?=null
    private var source: IecSourceCoordinator?=null
    @Volatile private var sink: IecAudioSink?=null
    private val intent=DigitalPlaybackIntent()
    private var closed=false
    private var configuredClaimed=false
    @Synchronized override fun claimConfiguredOwner(): Boolean {
        if (closed || configuredClaimed || authorization != null || source != null || sink != null) return false
        configuredClaimed = true; return true
    }
    private var retiredCallback: (() -> Unit)? = null
    private val retirementPoll = object : Runnable {
        override fun run() {
            val callback = synchronized(this@IecPlaybackComponent) {
                if (retirementProved()) retiredCallback.also { retiredCallback = null } else null
            }
            if (callback != null) callback() else synchronized(this@IecPlaybackComponent) {
                if (closed && retiredCallback != null) callbackHandler.postDelayed(this, 250)
            }
        }
    }
    @Synchronized override fun retirementProved(): Boolean = closed && (sink?.retirementProved() ?: true)
    @Synchronized override fun onRetirementProved(callback: () -> Unit) { check(retiredCallback == null); retiredCallback = callback; if (closed) callbackHandler.post(retirementPoll) }
    @Synchronized override fun bindCore(authorization: IecAuthorization,source: IecSourceCoordinator) {
        check(this.authorization==null && plan.transport==DigitalTransport.CUSTOM_IEC && plan.customIecEnabled)
        check(plan.generation==authorization.routeGeneration && plan.encoding==authorization.carrier.encoding &&
            plan.sampleRate==authorization.carrier.sampleRate && plan.channelMask==authorization.carrier.channelMask &&
            platformAttributes(attributes)==authorization.attributes)
        if(authorization.purpose==IecPurpose.VIRTUAL_ONLY) check(plan.route.virtualOnly && device==null && virtualControl!=null)
        else check(!plan.route.virtualOnly && device!=null && virtualControl==null)
        this.authorization=authorization; this.source=source
    }
    override fun createSink(context: Context,lease: DigitalOutputLeaseBridge,onUnavailable: () -> Unit,onTerminalFailure: (String) -> Unit): AudioSink {
        check(!closed && sink==null)
        val bridge=object : DigitalLeaseBridge {
            override fun acquire(planGeneration: Long,openToken: Long)=lease.acquire(planGeneration,openToken)
            override fun isRetiring(planGeneration: Long)=lease.isRetiring(planGeneration)
            override fun beginRetirement(planGeneration: Long,openToken: Long)=lease.beginRetirement(planGeneration,openToken)
            override fun onReleased(planGeneration: Long,openToken: Long)=lease.onReleased(planGeneration,openToken)
            override fun abandonUnopened(planGeneration: Long,openToken: Long)=lease.abandonUnopened(planGeneration,openToken)
            override fun isCurrent(planGeneration: Long,openToken: Long)=lease.isCurrent(planGeneration,openToken)
        }
        return IecAudioSink(context,requireNotNull(authorization),requireNotNull(source),plan,device,attributes,DigitalLease(bridge),
            callbackHandler,intent,routeGeneration,onUnavailable,{ reason -> onTerminalFailure(reason.name); onFailure(reason) },onEvidence,virtualControl,audit)
            .also { sink=it }
    }
    override fun createRenderer(context: Context,selector: MediaCodecSelector,handler: Handler,
        listener: AudioRendererEventListener,sink: AudioSink): Renderer = IecPassthroughRenderer(sink,requireNotNull(this.sink),handler,listener)
    override fun setPlayWhenReady(playing: Boolean) { intent.setPlaying(playing); sink?.onApplicationIntent(playing) }
    override fun onExplicitSeek(epoch: Long,positionMs: Long) { sink?.beginSeek(epoch,positionMs) }
    @Synchronized override fun close() { if (!closed) { closed = true; intent.setPlaying(false); try { sink?.release() } finally { if (retiredCallback != null) callbackHandler.post(retirementPoll) } } }
}

/** Synthetic-only test control. It cannot create a physical route/qualification receipt. */
class IecVirtualControl internal constructor() {
    @Volatile internal var target: IecVirtualOutput?=null
    @Volatile private var allowanceBytes: Int=16
    internal fun nextAllowance(): Int = allowanceBytes
    /** Restricts each synthetic write; zero models backpressure and negative values model errors. */
    fun setWriteAllowance(bytes: Int) { require(bytes<=4096 && (bytes<0 || bytes%4==0)); allowanceBytes=bytes }
    fun submittedBytes(): Long = target?.submittedBytes() ?: 0L
    fun audioSessionId(): Int? = target?.audioSessionId
    fun confirmRoute() { target?.confirm() }
    fun invalidateRoute() { target?.invalidate() }
    fun presentFrames(frames: Long) { target?.present(frames) }
    companion object { fun createForVirtualTests()=IecVirtualControl() }
}
