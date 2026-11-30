package dev.usbdac.player

import android.media.AudioDeviceInfo
import android.media.AudioRouting
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import androidx.media3.common.PlaybackParameters
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.audio.AudioOutput
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

data class IecPhysicalRouteEvidence(val generation: Long, val endpoints: List<IecAttachment>, val confirmed: Boolean,
    val confirmedAtMs: Long?, val invalidatedAtMs: Long?, val failure: String?, val acceptedBytes: Long, val coverage: String)

/** Core owns the actual track and its per-write route, budget and source-ticket checks. */
class CoreIecPhysicalOutput internal constructor(
    private val track: AudioTrack, private val auth: IecAuthorization, private val source: IecSourceCoordinator,
    private val sourceEpoch: Long, private val lease: DigitalOutputLeaseBridge, private val token: Long,
    private val device: AudioDeviceInfo, private val handler: Handler,
    private val onFailure: (String) -> Unit, private val onConfirmed: (Boolean) -> Unit,
    private val onRetired: () -> Unit, private val onEvidence: (IecPhysicalRouteEvidence) -> Unit,
) : AudioOutput {
    private val listeners=CopyOnWriteArraySet<AudioOutput.Listener>()
    private val closed=AtomicBoolean(false)
    private val retirementSettled=AtomicBoolean(false)
    private val worker=Executors.newSingleThreadExecutor { r -> Thread(r,"usbdac-core-iec-retire").apply { isDaemon=true } }
    private val clock=IecCarrierClock(auth.carrier.sampleRate)
    private val gate=GuardedRouteState(requireNotNull(auth.attachment),true,{ if(source.permitsOutput(sourceEpoch) && auth.valid(SystemClock.elapsedRealtime())) auth.routeGeneration else Long.MIN_VALUE },
        auth.routeGeneration,"ROUTE_INVALIDATED","ROUTE_MISMATCH","ROUTE_UNVERIFIED")
    private val pending=GuardedPendingPayload()
    private val scratch=ShortArray(12288)
    private var active: ByteBuffer?=null
    private var owned: ByteArray?=null
    private var ticket: IecSourceFacts?=null
    private var startedBurst=false
    private var playing=false
    private var failed=false
    private val generation=auth.routeGeneration
    private val routeListener=AudioRouting.OnRoutingChangedListener { synchronized(this) { if(!closed.get()) inspect() } }
    private val deadline=object : Runnable {
        override fun run() = synchronized(this@CoreIecPhysicalOutput) {
            if(!closed.get() && playing && inspect()!=GuardedRouteState.Decision.FAIL) handler.postDelayed(this,200)
        }
    }
    private val retirementDeadline=Runnable {
        if(retirementSettled.compareAndSet(false,true)) { auth.physicalLedger.failed(); source.fail(); onFailure("RETIREMENT_UNRESOLVED") }
    }
    init { clock.observe(track.playbackHeadPosition.toLong()); track.addOnRoutingChangedListener(routeListener,handler) }
    private fun fail(reason: String): Nothing {
        if(!failed) { failed=true; auth.physicalLedger.failed(); source.fail(); gate.fail(reason,SystemClock.elapsedRealtime()); onConfirmed(false); onFailure(reason) }
        throw AudioOutput.WriteException(AudioTrack.ERROR_INVALID_OPERATION,false)
    }
    private fun inspect(): GuardedRouteState.Decision {
        if(source.retiringForSeek(sourceEpoch)) { onConfirmed(false); return GuardedRouteState.Decision.WAIT }
        val devices=runCatching { if(Build.VERSION.SDK_INT>=36) track.routedDevices else listOfNotNull(track.routedDevice) }.getOrDefault(emptyList())
        if(devices.size>1) gate.fail("ROUTE_MISMATCH",SystemClock.elapsedRealtime())
        val observed=devices.singleOrNull()?.let { IecAttachment(it.id,it.type,if(Build.VERSION.SDK_INT>=28) it.address.orEmpty() else null) }
        val decision=gate.check(observed,SystemClock.elapsedRealtime())
        runCatching { onEvidence(IecPhysicalRouteEvidence(generation,devices.map { IecAttachment(it.id,it.type,if(Build.VERSION.SDK_INT>=28) it.address.orEmpty() else null) },
            gate.isConfirmed(),gate.confirmedAtMs,gate.invalidatedAtMs,gate.failure,gate.acceptedBytes,
            if(Build.VERSION.SDK_INT>=36) "all_reported_endpoints" else "singular_mirroring_unknown")) }
        if(gate.isConfirmed()) auth.physicalLedger.confirmed(token,sourceEpoch,SystemClock.elapsedRealtime())
        onConfirmed(gate.isConfirmed())
        if(decision==GuardedRouteState.Decision.FAIL && !failed) { failed=true; auth.physicalLedger.failed(); source.fail(); onFailure(gate.failure ?: "ROUTE_UNVERIFIED") }
        return decision
    }
    @Synchronized override fun play() {
        if(closed.get() || failed || playing) return
        playing=true; gate.play(SystemClock.elapsedRealtime())
        try { track.play() } catch (_: Throwable) { fail("PHYSICAL_WRITE_FAILED") }
        inspect()
        handler.removeCallbacks(deadline); handler.postDelayed(deadline,200)
    }
    @Synchronized override fun pause() { playing=false; handler.removeCallbacks(deadline); gate.pause(); onConfirmed(false); if(!closed.get()) try { track.pause() } catch (_: Throwable) { fail("PHYSICAL_WRITE_FAILED") } }
    @Synchronized override fun stop() { pause(); if(!closed.get()) try { track.stop() } catch (_: Throwable) { fail("PHYSICAL_WRITE_FAILED") } }
    @Synchronized override fun write(buffer: ByteBuffer, encodedAccessUnitCount: Int, presentationTimeUs: Long): Boolean {
        // A deliberate seek seals the old generation immediately. A write that was
        // not already admitted remains untouched while the matching track retires.
        if(source.retiringForSeek(sourceEpoch)) return false
        if(closed.get() || failed || !lease.isCurrent(generation,token)) fail("LEASE_UNAVAILABLE")
        val pts=pending.resolvePts(buffer,encodedAccessUnitCount,presentationTimeUs) ?: fail("POLICY_CHANGED")
        if(encodedAccessUnitCount!=1) fail("POLICY_CHANGED")
        if(active==null) {
            val current=source.nextBurstTicket() ?: fail("POLICY_CHANGED")
            if(current.generation!=sourceEpoch || current.sourcePtsUs!=pts) fail("POLICY_CHANGED")
            owned=try { IecBurstEnvelope.copyAndCheck(buffer,auth.codec,current.payloadSha256) } catch (_: Throwable) { fail("POLICY_CHANGED") }
            active=buffer; ticket=current; startedBurst=false
        }
        if(active!==buffer) fail("POLICY_CHANGED")
        when(inspect()) {
            GuardedRouteState.Decision.WAIT -> { pending.remember(buffer,encodedAccessUnitCount,pts); return false }
            GuardedRouteState.Decision.FAIL -> fail(gate.failure ?: "ROUTE_UNVERIFIED")
            GuardedRouteState.Decision.ALLOW -> Unit
        }
        val bytes=requireNotNull(owned); val initial=bytes.size-buffer.remaining()
        val count=minOf(buffer.remaining(),scratch.size*2)/2
        for(i in 0 until count) { val p=initial+i*2; scratch[i]=((bytes[p].toInt() and 255) or ((bytes[p+1].toInt() and 255) shl 8)).toShort() }
        val reservation=auth.reserveWrite(SystemClock.elapsedRealtime(),count*2,!startedBurst) ?: fail("POLICY_CHANGED")
        val result=try { track.write(scratch,0,count,AudioTrack.WRITE_NON_BLOCKING) }
            catch (_: Throwable) { auth.settleWrite(reservation,0); fail("PHYSICAL_WRITE_FAILED") }
        if(result<0) { auth.settleWrite(reservation,0); fail("PHYSICAL_WRITE_FAILED") }
        val actual=result.toLong()*2; val valid=auth.settleWrite(reservation,actual)
        if(result>0) {
            startedBurst=true
            auth.physicalLedger.accepted(token,sourceEpoch,actual)
            if(valid && result<=count && result%2==0) clock.acceptedBytes(actual)
            buffer.position(buffer.position()+minOf(actual,buffer.remaining().toLong()).toInt())
            gate.accepted(minOf(actual,Int.MAX_VALUE.toLong()).toInt())
        }
        if(!valid || result>count || result%2!=0) fail("PHYSICAL_WRITE_FAILED")
        if(!buffer.hasRemaining()) {
            check(source.acknowledgeBurst(requireNotNull(ticket),token,sourceEpoch))
            active=null; owned=null; ticket=null; pending.clear(); return true
        }
        pending.remember(buffer,encodedAccessUnitCount,pts); return false
    }
    @Synchronized override fun flush() { fail("POLICY_CHANGED") }
    override fun release() {
        if(!closed.compareAndSet(false,true)) return
        synchronized(this) {
            val current=active
            val prefix=if(current==null) 0 else (owned?.size ?: 0)-current.remaining()
            auth.physicalLedger.discardCarrier(token,sourceEpoch,source.discardRetiredTickets(sourceEpoch),prefix)
        }
        // Drain sealed route and authorization while playing. Cleanup uses only that
        // bounded seal and does not require a fresh authorization after EOS pause.
        handler.removeCallbacks(deadline)
        if(runCatching { track.removeOnRoutingChangedListener(routeListener) }.isFailure) { auth.physicalLedger.failed(); source.fail(); onFailure("RETIREMENT_UNRESOLVED") }
        lease.beginRetirement(generation,token)
        if(!handler.postDelayed(retirementDeadline,5000)) { auth.physicalLedger.failed(); source.fail(); onFailure("RETIREMENT_UNRESOLVED") }
        worker.execute {
            val released=synchronized(this) { runCatching { track.release(); track.state==AudioTrack.STATE_UNINITIALIZED }.getOrDefault(false) }
            val posted=handler.post {
                val timely=retirementSettled.compareAndSet(false,true)
                handler.removeCallbacks(retirementDeadline)
                if(released) {
                    lease.onReleased(generation,token)
                    if(lease.isRetiring(generation)) { auth.physicalLedger.failed(); source.fail(); onFailure("RETIREMENT_UNRESOLVED") }
                    else { if(timely) auth.physicalLedger.retired(token,sourceEpoch,SystemClock.elapsedRealtime()); source.physicalRetirement(sourceEpoch,SystemClock.elapsedRealtime()); listeners.forEach { it.onReleased() }; onRetired() }
                }
                else { auth.physicalLedger.failed(); source.fail(); onFailure("RETIREMENT_UNRESOLVED") }
            }
            if(!posted) { auth.physicalLedger.failed(); source.fail(); onFailure("RETIREMENT_UNRESOLVED") }
            worker.shutdown()
        }
    }
    @Synchronized fun clockReliable()=clock.reliable
    @Synchronized override fun getPositionUs(): Long {
        if(!closed.get()) {
            val head=try { track.playbackHeadPosition } catch (_: Throwable) { fail("PHYSICAL_WRITE_FAILED") }
            clock.observe(head.toLong())
            if(clock.reliable && clock.acceptedFrames()>0 && clock.playedFrames()>=clock.acceptedFrames() && active==null &&
                gate.isConfirmed() && source.permitsOutput(sourceEpoch) && source.physicalSourceEnded())
                auth.physicalLedger.drained(token,sourceEpoch,true,SystemClock.elapsedRealtime())
        }
        return clock.positionUs()
    }
    override fun setVolume(volume: Float) { if(volume!=1f) fail("ATTENUATION_UNAVAILABLE") }
    override fun isOffloadedPlayback()=false
    override fun getAudioSessionId()=track.audioSessionId
    override fun getSampleRate()=auth.carrier.sampleRate
    override fun getBufferSizeInFrames()=track.bufferSizeInFrames.toLong()
    override fun getPlaybackParameters()=PlaybackParameters.DEFAULT
    override fun isStalled()=false
    override fun addListener(listener: AudioOutput.Listener) { listeners.add(listener) }
    override fun removeListener(listener: AudioOutput.Listener) { listeners.remove(listener) }
    override fun setPlaybackParameters(playbackParameters: PlaybackParameters) { require(playbackParameters==PlaybackParameters.DEFAULT) }
    override fun setOffloadDelayPadding(delayInFrames: Int,paddingInFrames: Int) { throw UnsupportedOperationException() }
    override fun setOffloadEndOfStream() { throw UnsupportedOperationException() }
    override fun setPlayerId(playerId: PlayerId) = Unit
    override fun attachAuxEffect(effectId: Int) { require(effectId==0) }
    override fun setAuxEffectSendLevel(level: Float) { require(level==0f) }
    override fun setPreferredDevice(device: AudioDeviceInfo?) { throw UnsupportedOperationException("Frozen route") }
}
