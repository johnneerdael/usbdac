package dev.usbdac.player

import android.content.Context
import android.os.Handler
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector

/** Per-player explicit digital component; source admission remains owned by the configured player. */
@UnstableApi
interface DigitalPlaybackComponent : AutoCloseable {
    fun createSink(context: Context, lease: DigitalOutputLeaseBridge, onUnavailable: () -> Unit,
        onTerminalFailure: (String) -> Unit): AudioSink
    fun createRenderer(context: Context, selector: MediaCodecSelector, handler: Handler,
        listener: AudioRendererEventListener, sink: AudioSink): Renderer
    fun setPlayWhenReady(playing: Boolean)
}

/** Pure per-item classification for composing an encoded route with PCM backends. */
@UnstableApi
interface PerItemDigitalRouting {
    /** False when the component requires all PCM to use its own digital output. */
    val supportsMixedPcmRouting: Boolean get() = true
    /** This selected digital endpoint owns decoded PCM as well as its coded route. */
    val ownsPcm: Boolean get() = false
    /** Reports only an output opened under the matching live configure revision. */
    fun setPcmOutputEvidenceListener(listener: ((DigitalPcmOutputEvidence) -> Unit)?) {}
    /** A candidate may still be refused by the frozen digital sink/route policy. */
    fun isEncodedCandidate(format: androidx.media3.common.Format): Boolean
}

@UnstableApi
data class DigitalPcmOutputEvidence(val configuration: DigitalConfigurationKey, val inputEncoding: Int, val outputEncoding: Int)

@UnstableApi
class DigitalConfigurationKey internal constructor(internal val leaseToken: Long,
    internal val period: androidx.media3.exoplayer.source.MediaSource.MediaPeriodId,
    internal val selectedStream: androidx.media3.exoplayer.source.SampleStream,
    internal val revision: Long, val inputEncoding: Int) {
    /** A diagnostic configuration revision; it grants no route or output authority. */
    fun revisionForReport(): Long = revision
}

/** A track token is attributed to the active router owner, and retired only by its release callback. */
enum class DigitalOutputLeaseAttempt { ACQUIRED, WAITING_RETIREMENT, UNAVAILABLE }

interface DigitalOutputLeaseBridge {
    fun acquire(planGeneration: Long, openToken: Long): DigitalOutputLeaseAttempt
    fun isRetiring(planGeneration: Long): Boolean
    fun isRetiring(planGeneration: Long, openToken: Long): Boolean = false
    fun beginRetirement(planGeneration: Long, openToken: Long)
    fun onReleased(planGeneration: Long, openToken: Long)
    fun abandonUnopened(planGeneration: Long, openToken: Long)
    fun isCurrent(planGeneration: Long, openToken: Long): Boolean
    fun currentConfiguration(): DigitalConfigurationKey? = null
    fun configuring(): DigitalConfigurationKey? = null
    /** Stage the exact raw continuation config on the already-bound router lease. */
    fun preparePcmConfiguration(config: AudioSink.AudioSinkConfig): DigitalConfigurationKey? = null
    fun isCurrentConfiguration(key: DigitalConfigurationKey): Boolean = false
}

/** Adapter into the router's single owner. An asynchronous output release retires one exact open. */
internal class RouterDigitalLeaseBridge(private val lease: SinkLease) : DigitalOutputLeaseBridge {
    private var owner: Long? = null
    private var selectedStream: androidx.media3.exoplayer.source.SampleStream? = null
    private var boundPeriod: androidx.media3.exoplayer.source.MediaSource.MediaPeriodId? = null
    private data class Open(val owner: Long, var retiring: Boolean = false)
    private val opens = mutableMapOf<Pair<Long, Long>, Open>()
    private var revision = 0L
    private var configuration: DigitalConfigurationKey? = null
    private var configuring = false
    @Synchronized fun bind(token: Long, stream: androidx.media3.exoplayer.source.SampleStream? = null,
        period: androidx.media3.exoplayer.source.MediaSource.MediaPeriodId? = null) { check(owner == null); owner = token; selectedStream = stream; boundPeriod = period }
    @Synchronized fun unbind() { check(opens.isEmpty()); owner = null; selectedStream = null; boundPeriod = null; configuration = null; configuring = false }
    @Synchronized fun configure(config: AudioSink.AudioSinkConfig): DigitalConfigurationKey? {
        configuration = null
        configuring = false
        val current = owner ?: return null
        val stream = selectedStream ?: return null
        val period = config.mediaPeriodId ?: return null
        if (period != boundPeriod) return null
        if (!lease.mayWrite(current)) return null
        return DigitalConfigurationKey(current, period, stream, ++revision, config.format.pcmEncoding).also { configuration = it; configuring = true }
    }
    @Synchronized override fun preparePcmConfiguration(config: AudioSink.AudioSinkConfig): DigitalConfigurationKey? {
        val key = configure(config); completeConfiguration(key); return key
    }
    @Synchronized fun completeConfiguration(key: DigitalConfigurationKey?) { if (configuration === key) configuring = false }
    @Synchronized fun invalidateConfiguration(key: DigitalConfigurationKey?) { if (configuration === key) { configuration = null; configuring = false } }
    @Synchronized override fun currentConfiguration(): DigitalConfigurationKey? = configuration?.takeIf { owner == it.leaseToken && lease.mayWrite(it.leaseToken) }
    @Synchronized override fun configuring(): DigitalConfigurationKey? = if (configuring) currentConfiguration() else null
    @Synchronized override fun isCurrentConfiguration(key: DigitalConfigurationKey): Boolean = currentConfiguration() == key
    @Synchronized fun captureOwner(): Long? = owner?.takeIf { !lease.isRetired(it) }
    @Synchronized fun isOwner(token: Long): Boolean = owner == token && !lease.isRetired(token)
    @Synchronized fun ownedConfiguration(): DigitalConfigurationKey? = configuration?.takeIf { owner == it.leaseToken && !lease.isRetired(it.leaseToken) }
    @Synchronized fun isOwnedConfiguration(key: DigitalConfigurationKey): Boolean = ownedConfiguration() === key
    @Synchronized override fun acquire(planGeneration: Long, openToken: Long): DigitalOutputLeaseAttempt {
        val current = owner ?: return DigitalOutputLeaseAttempt.UNAVAILABLE
        if (!lease.mayWrite(current)) return DigitalOutputLeaseAttempt.UNAVAILABLE
        if (opens.isNotEmpty()) return if (isRetiring(planGeneration)) DigitalOutputLeaseAttempt.WAITING_RETIREMENT else DigitalOutputLeaseAttempt.UNAVAILABLE
        opens[planGeneration to openToken] = Open(current)
        lease.trackOpened(current)
        return DigitalOutputLeaseAttempt.ACQUIRED
    }
    @Synchronized override fun isRetiring(planGeneration: Long): Boolean = opens.any { (key, value) ->
        key.first == planGeneration && value.owner == owner && value.retiring && !lease.isRetired(value.owner)
    }
    @Synchronized override fun isRetiring(planGeneration: Long, openToken: Long): Boolean =
        opens[planGeneration to openToken]?.let { it.owner == owner && it.retiring && !lease.isRetired(it.owner) } == true
    @Synchronized override fun beginRetirement(planGeneration: Long, openToken: Long) { opens[planGeneration to openToken]?.retiring = true }
    @Synchronized override fun onReleased(planGeneration: Long, openToken: Long) {
        val key = planGeneration to openToken
        if (opens[key]?.retiring == true) opens.remove(key)?.let { lease.trackReleased(it.owner) }
    }
    @Synchronized override fun abandonUnopened(planGeneration: Long, openToken: Long) {
        opens.remove(planGeneration to openToken)?.let { lease.trackReleased(it.owner) }
    }
    @Synchronized override fun isCurrent(planGeneration: Long, openToken: Long): Boolean =
        opens[planGeneration to openToken]?.let { !it.retiring && it.owner == owner && lease.mayWrite(it.owner) } == true
}

/** Library-owned explicit IEC component. Merely installing one does not authorize native/output use. */
@UnstableApi
interface IecCustomPlaybackComponent : DigitalPlaybackComponent {
    val iecRequest: IecRequest
    fun bindCore(authorization: IecAuthorization, source: IecSourceCoordinator)
    fun onExplicitSeek(epoch: Long, positionMs: Long)
}

/** Library component exposes exact physical, worker and packer retirement. */
@UnstableApi
interface ConfiguredIecRetirementComponent : IecCustomPlaybackComponent {
    /** One-shot library-owned claim; false must not close the existing owner. */
    fun claimConfiguredOwner(): Boolean
    fun retirementProved(): Boolean
    fun onRetirementProved(callback: () -> Unit)
}

/** Core-owned bridge used by the admitted source component; every first-AU binding is epoch-bound. */
class IecSourceCoordinator internal constructor(private val lifecycle: IecLifecycle) {
    private var routerLease: RouterDigitalLeaseBridge?=null
    @Synchronized internal fun bindRouter(lease: RouterDigitalLeaseBridge) { check(routerLease==null); routerLease=lease }
    @Synchronized internal fun physicalLease(auth: IecAuthorization): DigitalOutputLeaseBridge {
        check(auth===authorization()); return checkNotNull(routerLease)
    }
    internal fun authorization()=lifecycle.authorization()
    internal fun nextSeekAction(positionMs: Long, fallback: Long)=lifecycle.nextSeekAction(positionMs,fallback)
    internal fun nextBurstTicket(): IecSourceFacts? = lifecycle.nextBurstTicket()
    internal fun discardRetiredTickets(epoch: Long): Int = lifecycle.discardRetiredTickets(epoch)
    internal fun acknowledgeBurst(facts: IecSourceFacts, token: Long, epoch: Long): Boolean = lifecycle.acknowledgeBurst(facts,token,epoch)
    internal fun physicalRetirement(oldEpoch: Long, nowMs: Long): Boolean = lifecycle.physicalRetirement(oldEpoch,nowMs)
    internal fun physicalSourceEnded(): Boolean = lifecycle.physicalSourceEnded()
    internal fun retiringForSeek(oldEpoch: Long): Boolean = lifecycle.retiringForSeek(oldEpoch)
    fun generation(): Long = lifecycle.snapshot().generation
    fun bindOccurrence(stream: IecAdmittedSampleStream, outerPeriodUid: Any, windowSequence: Long): IecOccurrenceBinding? =
        lifecycle.bindOccurrence(stream,outerPeriodUid,windowSequence)
    fun permitsOutput(epoch: Long): Boolean = lifecycle.permitsOutput(epoch)
    fun isActive(): Boolean = lifecycle.snapshot().state==IecLifecycle.State.ACTIVE
    fun awaitingFirstAu(): Boolean = lifecycle.snapshot().state==IecLifecycle.State.AWAITING_AU
    fun bindFirst(facts: IecSourceFacts, nowMs: Long): IecFirstAuBinding? = lifecycle.bindFirst(facts,nowMs)
    fun checkAu(facts: IecSourceFacts): Boolean = lifecycle.checkAu(facts)
    fun commitAu(facts: IecSourceFacts): Boolean = lifecycle.commitAu(facts)
    fun prepared(binding: IecFirstAuBinding, facts: IecSourceFacts, nowMs: Long): Boolean = lifecycle.prepared(binding,facts,nowMs)
    internal fun beginSeek(actionId: Long, positionMs: Long, nowMs: Long): Long? = lifecycle.beginSeek(actionId,positionMs,nowMs)
    fun onRetired(epoch: Long, verified: Boolean, nowMs: Long): Boolean = lifecycle.virtualRetirement(epoch,verified,nowMs)
    fun onSourceSeekAck(epoch: Long, positionMs: Long, valid: Boolean, nowMs: Long): Boolean = lifecycle.sourceSeekAck(epoch,positionMs,valid,nowMs)
    fun fail() = lifecycle.fail()
    internal fun close() = lifecycle.close()
}
