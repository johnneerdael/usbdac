package dev.usbdac.player.iec

import android.content.Context
import android.media.AudioDeviceInfo
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.AudioAttributes as MediaAttributes
import androidx.media3.common.AuxEffectInfo
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackParameters
import androidx.media3.exoplayer.audio.AudioOutput
import androidx.media3.exoplayer.audio.AudioSink
import dev.usbdac.player.*
import dev.usbdac.player.digital.*
import java.nio.ByteBuffer
import java.util.concurrent.Executors

/** Inert until a protected, complete first AU is inspected and core binds its receipt. */
internal class IecAudioSink(private val context: Context, private val authority: IecAuthorization,
    private val source: IecSourceCoordinator, private val plan: DigitalPlaybackPlan, private val device: AudioDeviceInfo?,
    private val attributes: android.media.AudioAttributes, private val lease: DigitalLease, private val callbackHandler: Handler,
    private val intent: DigitalPlaybackIntent, private val routeGeneration: () -> Long, private val onUnavailable: () -> Unit,
    private val onFailure: (DigitalFailure) -> Unit, private val onEvidence: (DigitalRouteEvidence) -> Unit,
    private val virtualControl: IecVirtualControl?, private val audit: IecFactoryAudit) : AudioSink {
    private val retirement = IecPlaybackRetirement()
    private val worker=Executors.newSingleThreadExecutor { r -> Thread(r,"usbdac-iec-prepare").apply { isDaemon=true } }
    private var listener: AudioSink.Listener?=null
    private var format: Format?=null
    private var occurrence: SourceOccurrence?=null
    private var stagedBuffer: ByteBuffer?=null
    private var stagedAu: QualifiedAu?=null
    private var pipeline: IecBurstPipeline?=null
    private var output: AudioOutput?=null
    private var sampleIndex=0L
    private var anchorPtsUs=0L
    @Volatile private var epoch=1L
    private var preparing=false
    private var pendingRetirementEpoch: Long?=null
    private var retiringOutputEpoch: Long?=null
    private var pendingSourceSeek: Pair<Long,Long>?=null
    private var seekExpiry: Runnable?=null
    private var sourceResetObserved=false
    private var sourceAckSent=false
    private var seekTargetPeriodUs: Long?=null
    private var inputEnded=false
    private var outputDrained=false
    private var clearBoundaryStarted=false
    private var clearBoundaryBytes: Long?=null
    private var released=false
    private var fatal: Throwable?=null
    private var mediaAttrs=MediaAttributes.DEFAULT
    private val sessionSelection=IecSessionSelection()
    private var playbackHandler: Handler?=null
    @Volatile private var routeConfirmed=false
    fun bindOccurrence(stream: IecAdmittedSampleStream, outerPeriodUid: Any, windowSequence: Long): IecOccurrenceBinding =
        checkNotNull(source.bindOccurrence(stream,outerPeriodUid,windowSequence)) { "IEC source occurrence binding denied" }
    @Synchronized fun isOutputUsable(): Boolean = !released && fatal==null && pipeline!=null && output!=null && routeConfirmed && source.permitsOutput(source.generation())
    @Synchronized fun setOccurrence(value: SourceOccurrence) {
        val old=occurrence
        if(old!=null && (old.admission.periodUid!=value.admission.periodUid || old.admission.windowSequence!=value.admission.windowSequence ||
            old.admission.uriSha256!=value.admission.uriSha256 || old.admission.contentId!=value.admission.contentId ||
            old.trackKey!=value.trackKey || old.formatRevision!=value.formatRevision ||
            (pendingSourceSeek==null && old.admission!==value.admission))) {
            fatal=IllegalStateException("IEC occurrence/format transition requires fresh selection"); source.fail(); return
        }
        if(old==null || pendingSourceSeek!=null) occurrence=value
    }
    @Synchronized override fun setListener(listener: AudioSink.Listener) { this.listener=listener }
    override fun supportsFormat(format: Format)=getFormatSupport(format)!=AudioSink.SINK_FORMAT_UNSUPPORTED
    override fun getFormatSupport(format: Format): Int {
        val mime=if(authority.codec==IecCodec.AC3) MimeTypes.AUDIO_AC3 else MimeTypes.AUDIO_E_AC3
        return if(format.sampleMimeType==mime && format.sampleRate==48000 && format.drmInitData==null) AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY else AudioSink.SINK_FORMAT_UNSUPPORTED
    }
    @Synchronized override fun configure(config: AudioSink.AudioSinkConfig) {
        if(!supportsFormat(config.format)) throw AudioSink.ConfigurationException("IEC format unqualified",config.format)
        val old=format
        if(old!=null && old!=config.format) { source.fail(); throw AudioSink.ConfigurationException("IEC format changed",config.format) }
        format=config.format
    }
    @Synchronized override fun handleBuffer(buffer: ByteBuffer,presentationTimeUs: Long,encodedAccessUnitCount: Int): Boolean {
        val configuredFormat=checkNotNull(format) { "IEC sink is not configured" }
        fatal?.let { throw AudioSink.WriteException(android.media.AudioTrack.ERROR_INVALID_OPERATION,configuredFormat,false) }
        if(released || inputEnded || clearBoundaryStarted || encodedAccessUnitCount!=1) throw AudioSink.WriteException(android.media.AudioTrack.ERROR_BAD_VALUE,configuredFormat,false)
        if(playbackHandler==null) playbackHandler=Handler(requireNotNull(Looper.myLooper()))
        if(stagedBuffer!=null && stagedBuffer!==buffer) throw AudioSink.WriteException(android.media.AudioTrack.ERROR_BAD_VALUE,configuredFormat,false)
        val active=pipeline
        if(active!=null) active.pump()
        if(stagedAu==null) {
            if(buffer.remaining() !in 8..24568) throw AudioSink.WriteException(android.media.AudioTrack.ERROR_BAD_VALUE,configuredFormat,false)
            val copy=ByteArray(buffer.remaining()); buffer.duplicate().get(copy)
            val occurrence=requireNotNull(occurrence) { "IEC source occurrence unavailable" }
            val au=IecAuInspector.inspect(copy,authority.codec,presentationTimeUs,sampleIndex,occurrence,source.generation())
            stagedBuffer=buffer; stagedAu=au
        }
        val au=requireNotNull(stagedAu)
        val pendingSeek=pendingSourceSeek
        if(pendingSeek!=null && !sourceAckSent) {
            if(!sourceResetObserved) return false
            val target=seekTargetPeriodUs ?: return false
            if(au.sourcePtsUs < target || au.sourcePtsUs-target > 32000) {
                source.fail(); throw AudioSink.WriteException(android.media.AudioTrack.ERROR_BAD_VALUE,configuredFormat,false)
            }
            source.onSourceSeekAck(pendingSeek.first,pendingSeek.second,true,SystemClock.elapsedRealtime())
            sourceAckSent=true
        }
        if(pipeline==null && !preparing && source.awaitingFirstAu()) {
            seekExpiry?.let(callbackHandler::removeCallbacks); seekExpiry=null; pendingSourceSeek=null; beginPrepare(au)
        }
        val ready=pipeline ?: return false
        if(!source.checkAu(au.sourceFacts())) { source.fail(); throw AudioSink.WriteException(android.media.AudioTrack.ERROR_BAD_VALUE,configuredFormat,false) }
        if(!ready.offer(au)) return false
        if(!source.commitAu(au.sourceFacts())) { source.fail(); throw AudioSink.WriteException(android.media.AudioTrack.ERROR_BAD_VALUE,configuredFormat,false) }
        buffer.position(buffer.limit()); stagedBuffer=null; stagedAu=null; sampleIndex+=1536
        ready.pump()
        return true
    }
    private fun beginPrepare(first: QualifiedAu) {
        check(!preparing && source.awaitingFirstAu())
        val binding=checkNotNull(source.bindFirst(first.sourceFacts(),SystemClock.elapsedRealtime())) { "IEC first AU authorization denied" }
        val selectedSession=sessionSelection.freeze()
        preparing=true; val attemptEpoch=epoch
        retirement.begin(attemptEpoch)
        val auditBefore = audit.snapshot()
        worker.execute {
            var session: IecPackerSession?=null; var target: AudioOutput?=null
            val result=runCatching {
                session=IecPackerSession.open(authority,binding,first,first.generation,audit)
                check(attemptEpoch==epoch && authority.valid(SystemClock.elapsedRealtime()))
                val evidence: (DigitalRouteEvidence) -> Unit = { value -> routeConfirmed=value.confirmed && value.failure==null; onEvidence(value) }
                val guardGeneration = { if(source.permitsOutput(first.generation) && authority.valid(SystemClock.elapsedRealtime())) routeGeneration() else Long.MIN_VALUE }
                target=if(authority.purpose==IecPurpose.VIRTUAL_ONLY) {
                    val token=when(val result=lease.acquire(plan.generation)) { is DigitalLease.Acquisition.Acquired -> result.token; else -> error("virtual lease unavailable") }
                    audit.beforeVirtual()
                    try {
                        val virtual=IecVirtualOutput(authority,plan.sampleRate,plan.route.requested,callbackHandler,selectedSession,maxWriteBytes=4096,
                            nextAllowance={ requireNotNull(virtualControl).nextAllowance() })
                        virtualControl!!.target=virtual
                        RouteGuardedAudioOutput(virtual,virtual,plan,lease,token,guardGeneration,callbackHandler,intent,{},onFailure,evidence) { outputRetired(attemptEpoch) }
                    } catch (error: Throwable) {
                        lease.abandonUnopened(plan.generation,token)
                        throw error
                    }
                } else CoreIecPhysicalFactory.open(context,authority,binding,first.sourceFacts(),source,requireNotNull(device),attributes,selectedSession,
                    callbackHandler,{ reason -> onFailure(DigitalFailure.entries.firstOrNull { it.name==reason } ?: DigitalFailure.POLICY_CHANGED) },
                    { confirmed -> routeConfirmed=confirmed },{ outputRetired(attemptEpoch) },{ route ->
                        val endpoints=route.endpoints.map { DigitalDeviceIdentity(it.id,it.type,it.address) }
                        onEvidence(DigitalRouteEvidence(route.generation,plan.route.requested,endpoints.singleOrNull(),plan.confirmation,
                            route.confirmedAtMs,route.invalidatedAtMs,route.failure?.let { value -> DigitalFailure.entries.firstOrNull { it.name==value } },
                            route.acceptedBytes,route.confirmed,endpoints,route.coverage))
                    },audit::beforePhysical)
                IecBurstPipeline(requireNotNull(session),authority.codec,requireNotNull(target),first.generation,first)
            }
            val dispatcher=playbackHandler ?: callbackHandler
            val delivered=dispatcher.post {
                synchronized(this) {
                    val current=attemptEpoch==epoch && !released
                    var published = false
                    try {
                        if(result.isSuccess && current && source.prepared(binding,first.sourceFacts(),SystemClock.elapsedRealtime())) {
                            pipeline=result.getOrThrow(); output=target; anchorPtsUs=first.sourcePtsUs
                            val actualSession=requireNotNull(output).audioSessionId
                            if(!sessionSelection.observed(actualSession)) throw IllegalStateException("IEC actual audio session mismatch")
                            listener?.onAudioSessionIdChanged(actualSession)
                            if(intent.isPlaying()) output?.play()
                            published = true
                        }
                    } catch (failure: Throwable) {
                        fatal = failure; source.fail(); runCatching { onFailure(DigitalFailure.POLICY_CHANGED) }
                    } finally {
                        if (!published) {
                            pipeline = null; output = null
                            try { result.getOrNull()?.close() ?: session?.close() } catch (_: Throwable) { retirement.unknown() }
                            if(target!=null) { try { target?.release() } catch (_: Throwable) { retirement.unknown() } }
                            else {
                                val after = audit.snapshot()
                                if (after.physicalTrackAttempts == auditBefore.physicalTrackAttempts &&
                                    after.virtualTargetCreates == auditBefore.virtualTargetCreates &&
                                    (session != null || after.nativeLoadAttempts == auditBefore.nativeLoadAttempts)) retirement.noPhysicalOutput(attemptEpoch)
                                else if (after.physicalTrackAttempts == auditBefore.physicalTrackAttempts) retirement.unknown()
                            }
                            if(target==null && !current && authority.purpose==IecPurpose.VIRTUAL_ONLY && retiringOutputEpoch==attemptEpoch)
                                pendingRetirementEpoch?.let { source.onRetired(it,true,SystemClock.elapsedRealtime()); pendingRetirementEpoch=null; retiringOutputEpoch=null }
                            if(current && fatal == null) {
                                fatal=result.exceptionOrNull() ?: IllegalStateException("Stale IEC preparation")
                                source.fail(); runCatching { onFailure(DigitalFailure.POLICY_CHANGED) }
                            }
                        }
                        preparing=false
                    }
                }
            }
            if(!delivered) {
                retirement.unknown()
                synchronized(this) {
                    try { result.getOrNull()?.close() ?: session?.close() } catch (_: Throwable) { retirement.unknown() }
                    try { target?.release() } catch (_: Throwable) { retirement.unknown() }
                    preparing=false; source.fail(); fatal=IllegalStateException("IEC preparation callback unavailable")
                }
                runCatching { onFailure(DigitalFailure.RETIREMENT_UNRESOLVED) }
            }
        }
    }
    @Synchronized private fun outputRetired(outputEpoch: Long) {
        retirement.retired(outputEpoch)
        if(retiringOutputEpoch!=outputEpoch) return
        pendingRetirementEpoch?.let { source.onRetired(it,true,SystemClock.elapsedRealtime()); pendingRetirementEpoch=null; retiringOutputEpoch=null }
    }
    @Synchronized fun beginSeek(newEpoch: Long, positionMs: Long) {
        val previousEpoch=epoch
        epoch=newEpoch; routeConfirmed=false; pendingSourceSeek=newEpoch to positionMs; sourceResetObserved=false; sourceAckSent=false; seekTargetPeriodUs=null
        seekExpiry?.let(callbackHandler::removeCallbacks)
        val expiry=Runnable {
            synchronized(this) {
                if(!released && pendingSourceSeek?.first==newEpoch) {
                    source.fail(); fatal=IllegalStateException("IEC seek witness expired"); onFailure(DigitalFailure.POLICY_CHANGED)
                }
            }
        }
        seekExpiry=expiry
        val remaining=(authority.expiresAtMs-SystemClock.elapsedRealtime()).coerceAtLeast(0L)
        if(!callbackHandler.postDelayed(expiry,remaining)) { source.fail(); fatal=IllegalStateException("IEC seek expiry unavailable"); onFailure(DigitalFailure.POLICY_CHANGED) }
        stagedAu=null; stagedBuffer=null; sampleIndex=0; inputEnded=false; outputDrained=false
        clearBoundaryStarted=false; clearBoundaryBytes=null
        val old=output; val oldPipeline=pipeline; output=null; pipeline=null
        var cleanupFailure: Throwable? = null
        try { oldPipeline?.close() } catch (error: Throwable) { retirement.unknown(); cleanupFailure = error }
        if(old==null) {
            if(preparing) { pendingRetirementEpoch=newEpoch; retiringOutputEpoch=previousEpoch } else source.onRetired(newEpoch,true,SystemClock.elapsedRealtime())
        } else {
            pendingRetirementEpoch=newEpoch; retiringOutputEpoch=previousEpoch
            try { old.release() } catch (error: Throwable) {
                retirement.unknown(); if (cleanupFailure == null) cleanupFailure = error else cleanupFailure.addSuppressed(error)
            }
        }
        cleanupFailure?.let { source.fail(); fatal = it; throw it }
    }
    @Synchronized fun onActualSourceReset(periodPositionUs: Long, periodWindowOffsetUs: Long) {
        val seek=pendingSourceSeek ?: return
        val target=runCatching { Math.subtractExact(Math.multiplyExact(seek.second,1000L),periodWindowOffsetUs) }.getOrNull()
        if(target==null || periodPositionUs!=target) { source.fail(); fatal=IllegalStateException("IEC source reset mismatch"); return }
        seekTargetPeriodUs=target; sourceResetObserved=true
    }
    @Synchronized override fun play() { output?.play() }
    @Synchronized override fun pause() {
        // Renderer stops during buffering as well as user pauses; only the application
        // intent owns the physical pause and the route-confirmation startup bridge.
        if(!intent.isPlaying()) { routeConfirmed=false; output?.pause() }
    }
    @Synchronized fun onApplicationIntent(playing: Boolean) {
        if(playing) output?.play() else { routeConfirmed=false; output?.pause() }
    }
    override fun handleDiscontinuity() { source.fail(); throw IllegalStateException("IEC discontinuity requires explicit seek transaction") }
    internal enum class ClearBoundaryState { WAITING, SUBMITTED, DRAINED, UNAVAILABLE }
    internal data class ClearBoundarySnapshot(val state: ClearBoundaryState, val acceptedAccessUnits: Long, val acceptedCarrierBytes: Long)

    /** Called only after the renderer has delivered its last owned clear AU. */
    @Synchronized fun beginClearBoundary(): Boolean {
        if (released || fatal != null || inputEnded || stagedAu != null || stagedBuffer != null) return false
        clearBoundaryStarted = true
        return true
    }

    /** Finishes owned bursts without changing source EOS or releasing the output. */
    @Synchronized fun advanceClearBoundary(): ClearBoundarySnapshot {
        fun state(value: ClearBoundaryState, bytes: Long = clearBoundaryBytes ?: 0L) =
            ClearBoundarySnapshot(value, sampleIndex / 1536, bytes)
        if (!clearBoundaryStarted || released || fatal != null || stagedAu != null || stagedBuffer != null)
            return state(ClearBoundaryState.UNAVAILABLE)
        if (preparing) return state(ClearBoundaryState.WAITING)
        val current = pipeline
        if (current == null) {
            return if (sampleIndex == 0L && output == null) state(ClearBoundaryState.DRAINED)
                else state(ClearBoundaryState.UNAVAILABLE)
        }
        try {
            if (clearBoundaryBytes == null) {
                if (!current.pump() || current.finishInput() != IecBurstPipeline.PackerEos.DRAINED)
                    return state(ClearBoundaryState.WAITING)
                if (current.hasNativeBacklog() || current.pendingCarrierBytes() != 0 || current.carrierAcceptedBytes % 4L != 0L)
                    return state(ClearBoundaryState.UNAVAILABLE)
                clearBoundaryBytes = current.carrierAcceptedBytes
                return state(ClearBoundaryState.SUBMITTED)
            }
            val out = output ?: return state(ClearBoundaryState.UNAVAILABLE)
            val frames = checkNotNull(clearBoundaryBytes) / 4
            val seconds = frames / plan.sampleRate
            if (seconds > Long.MAX_VALUE / 1_000_000L) return state(ClearBoundaryState.UNAVAILABLE)
            val requiredUs = seconds * 1_000_000L + (frames % plan.sampleRate) * 1_000_000L / plan.sampleRate
            // Reading the real position also advances the physical head tracker.
            val positionUs = out.positionUs
            val reliable = when (out) {
                is RouteGuardedAudioOutput -> out.carrierClockReliable()
                is CoreIecPhysicalOutput -> out.clockReliable()
                else -> false
            }
            return state(if (reliable && positionUs >= requiredUs) ClearBoundaryState.DRAINED else ClearBoundaryState.WAITING)
        } catch (_: Exception) {
            return state(ClearBoundaryState.UNAVAILABLE)
        }
    }
    @Synchronized override fun playToEndOfStream() { inputEnded=true; pipeline?.finishInput() }
    @Synchronized override fun isEnded(): Boolean {
        if(outputDrained) return true
        val p=pipeline ?: return false
        if(!inputEnded || fatal!=null) return false
        if(!p.pump()) return false
        if(p.finishInput()!=IecBurstPipeline.PackerEos.DRAINED) return false
        val out=output ?: return false
        val requiredFrames=p.carrierAcceptedBytes/4
        val seconds=requiredFrames/plan.sampleRate
        if(seconds>Long.MAX_VALUE/1_000_000L) return false
        val requiredUs=seconds*1_000_000L+(requiredFrames%plan.sampleRate)*1_000_000L/plan.sampleRate
        val position=out.positionUs
        val reliable=when(out) {
            is RouteGuardedAudioOutput -> out.carrierClockReliable()
            is CoreIecPhysicalOutput -> out.clockReliable()
            else -> false
        }
        if(!reliable || position<requiredUs) return false
        // Retire immediately after the measured drain so physical completion can be
        // delivered during its bounded cleanup window without waiting for app release.
        outputDrained=true; output=null; pipeline=null; p.close(); out.release()
        return true
    }
    @Synchronized override fun hasPendingData(): Boolean {
        if(released) return false
        val p=pipeline
        val frames=(p?.carrierAcceptedBytes ?: 0)/4
        val seconds=frames/plan.sampleRate
        val required=if(seconds>Long.MAX_VALUE/1_000_000L) Long.MAX_VALUE else seconds*1_000_000L+(frames%plan.sampleRate)*1_000_000L/plan.sampleRate
        val submittedPending=p!=null && output?.positionUs?.let { pos -> pos < required }==true
        return preparing || stagedAu!=null || p?.hasNativeBacklog()==true || submittedPending
    }
    @Synchronized override fun getCurrentPositionUs(sourceEnded: Boolean): Long = output?.positionUs?.let { anchorPtsUs+it } ?: AudioSink.CURRENT_POSITION_NOT_SET
    @Synchronized private fun rejectControl(message: String): Nothing {
        source.fail(); routeConfirmed=false; fatal=IllegalStateException(message); onUnavailable()
        throw requireNotNull(fatal)
    }
    override fun setPlaybackParameters(playbackParameters: PlaybackParameters) { if(playbackParameters!=PlaybackParameters.DEFAULT) rejectControl("IEC speed change unavailable") }
    override fun getPlaybackParameters()=PlaybackParameters.DEFAULT
    override fun setSkipSilenceEnabled(skipSilenceEnabled: Boolean) { if(skipSilenceEnabled) rejectControl("IEC skip silence unavailable") }
    override fun getSkipSilenceEnabled()=false
    override fun setAudioAttributes(audioAttributes: MediaAttributes) { if(platformAttributes(audioAttributes.platformAudioAttributes)!=authority.attributes) rejectControl("IEC audio attributes changed"); mediaAttrs=audioAttributes }
    override fun getAudioAttributes()=mediaAttrs
    override fun setPreferredDevice(preferredDevice: AudioDeviceInfo?) {
        // Media3 sends its default null preference during renderer setup; it must not mutate
        // the device frozen by our own output factory.
        if(preferredDevice==null) return
        if(authority.purpose==IecPurpose.VIRTUAL_ONLY || device==null ||
            DigitalDeviceIdentity.from(preferredDevice)!=DigitalDeviceIdentity.from(device)) {
            rejectControl("IEC selected route cannot be changed")
        }
    }
    override fun setVirtualDeviceId(virtualDeviceId: Int) { if(virtualDeviceId!=C.INDEX_UNSET && virtualDeviceId!=0) rejectControl("IEC virtual device unavailable") }
    override fun setOffloadMode(offloadMode: Int) { if(offloadMode!=AudioSink.OFFLOAD_MODE_DISABLED) rejectControl("IEC offload unavailable") }
    @Synchronized override fun setAudioSessionId(audioSessionId: Int) {
        if(!sessionSelection.update(audioSessionId)) rejectControl("IEC audio session change unavailable")
    }
    override fun setAuxEffectInfo(auxEffectInfo: AuxEffectInfo) { if(auxEffectInfo.effectId!=0) rejectControl("IEC audio effects unavailable") }
    override fun getAudioTrackBufferSizeUs()=AudioSink.CURRENT_POSITION_NOT_SET
    override fun enableTunnelingV21() { throw UnsupportedOperationException("IEC tunneling unavailable") }
    override fun disableTunneling() = Unit
    @Synchronized override fun setVolume(volume: Float) {
        if(volume!=1f) {
            source.fail(); fatal=IllegalStateException("IEC attenuation unavailable"); routeConfirmed=false
            try { output?.setVolume(volume) } finally { onUnavailable() }
        }
    }
    @Synchronized override fun flush() {
        var cleanupFailure: Throwable? = null
        if(output!=null && pendingSourceSeek==null) {
            source.fail(); fatal=IllegalStateException("IEC reset requires explicit transaction")
            val old=output; val oldPipeline=pipeline; output=null; pipeline=null
            try { old?.release() } catch (error: Throwable) { retirement.unknown(); cleanupFailure = error }
            try { oldPipeline?.close() } catch (error: Throwable) {
                retirement.unknown(); if (cleanupFailure == null) cleanupFailure = error else cleanupFailure.addSuppressed(error)
            }
        }
        stagedAu=null; stagedBuffer=null; clearBoundaryStarted=false; clearBoundaryBytes=null
        cleanupFailure?.let { throw it }
    }
    @Synchronized override fun reset() { flush() }
    @Synchronized fun retirementProved(): Boolean = retirement.proved(worker.isTerminated, preparing)
    @Synchronized override fun release() {
        if(released) return
        released=true; epoch++; val old=output; val oldPipeline=pipeline; output=null; pipeline=null
        retirement.closeAdmission()
        seekExpiry?.let(callbackHandler::removeCallbacks); seekExpiry=null
        var failure: Throwable? = null
        try { oldPipeline?.close() } catch (error: Throwable) { retirement.unknown(); failure = error }
        try { old?.release() } catch (error: Throwable) { retirement.unknown(); if (failure == null) failure = error else failure.addSuppressed(error) }
        worker.shutdown()
        failure?.let { throw it }
    }
}
