package dev.usbdac.player.digital

import android.media.AudioTrack
import android.os.Handler
import android.os.SystemClock
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioOutput
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/** Guards the very AudioTrack returned by Media3; a refused write never touches the supplied buffer. */
@UnstableApi
class RouteGuardedAudioOutput(
    private val delegate: AudioOutput,
    private val surface: DigitalRouteSurface,
    private val plan: DigitalPlaybackPlan,
    private val lease: DigitalLease,
    private val openToken: Long,
    private val generation: () -> Long,
    private val handler: Handler,
    private val intent: DigitalPlaybackIntent,
    private val onChanged: () -> Unit,
    private val report: (DigitalFailure) -> Unit,
    private val onEvidence: (DigitalRouteEvidence) -> Unit,
    private val onRetired: () -> Unit = {},
) : AudioOutput by delegate {
    private data class Refusal(val buffer: ByteBuffer, val before: Int, val error: Throwable)
    private var refusal: Refusal? = null
    @Synchronized internal fun consumePreDelegateRefusal(buffer: ByteBuffer, before: Int, after: Int, error: Throwable): Boolean {
        val value = refusal; refusal = null
        return value != null && value.buffer === buffer && value.before == before && before == after && value.error === error
    }
    private fun refuseBeforeDelegate(buffer: ByteBuffer, before: Int): Nothing {
        val error = AudioOutput.WriteException(AudioTrack.ERROR_INVALID_OPERATION, false)
        if (buffer.position() == before) refusal = Refusal(buffer, before, error)
        throw error
    }
    private val gate = RouteGate(plan, generation)
    private val released = AtomicBoolean(false)
    private var started = false
    private val failureReported = AtomicBoolean(false)
    private val retirementConfirmed = AtomicBoolean(false)
    private val retirementDeadline = Runnable {
        if (!retirementConfirmed.get()) {
            gate.fail(DigitalFailure.RETIREMENT_UNRESOLVED, SystemClock.elapsedRealtime())
            reportFailureOnce()
        }
    }
    private var observedDevice: DigitalDeviceIdentity? = null
    private var observedEndpoints: List<DigitalDeviceIdentity> = emptyList()
    private val payload = PayloadForwarder(gate, allowInitialDrainMarker = plan.transport == DigitalTransport.PLATFORM_PCM)
    private val deadline = object : Runnable {
        override fun run() = synchronized(this@RouteGuardedAudioOutput) {
            if (released.get()) return@synchronized
            val decision = inspect()
            onChanged()
            if (decision != RouteGate.Decision.FAIL && started && intent.isPlaying()) handler.postDelayed(this, 200)
        }
    }
    private val routing = { if (!released.get()) { inspect(); onChanged() } }
    private val releaseListener = object : AudioOutput.Listener {
        override fun onPositionAdvancing(playoutStartSystemTimeMs: Long) = Unit
        override fun onOffloadDataRequest() = Unit
        override fun onOffloadPresentationEnded() = Unit
        override fun onUnderrun() = Unit
        override fun onReleased() {
            delegate.removeListener(this)
            if (runCatching { surface.retirementVerified() }.getOrDefault(false)) {
                retirementConfirmed.set(true)
                handler.removeCallbacks(retirementDeadline)
                lease.released(plan.generation, openToken)
                onRetired()
            } else {
                gate.fail(DigitalFailure.RETIREMENT_UNRESOLVED, SystemClock.elapsedRealtime())
                reportFailureOnce()
            }
        }
    }
    init {
        delegate.addListener(releaseListener)
        try { surface.attach(handler, routing) } catch (error: Throwable) { delegate.removeListener(releaseListener); throw error }
    }
    @Synchronized private fun inspect(): RouteGate.Decision {
        val endpoints = runCatching { if (plan.transport==DigitalTransport.CUSTOM_IEC) surface.observedDevices() else listOfNotNull(surface.observed()) }.getOrDefault(emptyList())
        observedEndpoints = endpoints.toList()
        val observed = if(endpoints.size==1) endpoints.first() else if(endpoints.isEmpty()) null else endpoints.firstOrNull { it!=plan.route.requested }
            ?: endpoints.first()
        if(plan.transport==DigitalTransport.CUSTOM_IEC && endpoints.size>1) gate.fail(DigitalFailure.ROUTE_MISMATCH,SystemClock.elapsedRealtime())
        observedDevice = observed
        val decision = gate.check(observed, SystemClock.elapsedRealtime())
        publishEvidence()
        if (decision == RouteGate.Decision.FAIL) reportFailureOnce()
        return decision
    }
    private fun reportFailureOnce() {
        val failure = gate.failure ?: return
        if (failureReported.compareAndSet(false, true)) report(failure)
    }
    private fun publishEvidence() = onEvidence(DigitalRouteEvidence(plan.generation, plan.route.requested, observedDevice,
        plan.confirmation, gate.confirmedAtMs, gate.invalidatedAtMs, gate.failure, gate.acceptedBytes,gate.isConfirmed(),observedEndpoints,surface.observationCoverage()))
    fun carrierClockReliable(): Boolean = (delegate as? DigitalCarrierClockEvidence)?.carrierClockReliable() == true
    @Synchronized override fun play() {
        if (released.get() || gate.failure != null || !intent.isPlaying()) return
        if (started) return
        started = true
        gate.play(SystemClock.elapsedRealtime())
        delegate.play()
        // An IEC route may already be observable when playback starts. Inspect it
        // immediately, since renderer readiness itself depends on confirmation.
        if (plan.transport == DigitalTransport.CUSTOM_IEC) inspect()
        handler.removeCallbacks(deadline)
        handler.postDelayed(deadline, 200)
    }
    @Synchronized override fun pause() { handler.removeCallbacks(deadline); started = false; gate.pause(); delegate.pause() }
    @Synchronized override fun stop() { handler.removeCallbacks(deadline); started = false; gate.pause(); delegate.stop() }
    @Synchronized override fun write(buffer: ByteBuffer, encodedAccessUnitCount: Int, presentationTimeUs: Long): Boolean {
        refusal = null
        val before = buffer.position()
        if (released.get() || !lease.isCurrent(plan.generation, openToken)) refuseBeforeDelegate(buffer, before)
        if (!intent.isPlaying()) {
            gate.pause(); started = false; handler.removeCallbacks(deadline)
            return try { payload.write(buffer, encodedAccessUnitCount, presentationTimeUs, RouteGate.Decision.WAIT,
                { gate.fail(DigitalFailure.POLICY_CHANGED, SystemClock.elapsedRealtime()) }) { error("Paused payload cannot be written") } }
            catch (_: RouteWriteRefused) { reportFailureOnce(); refuseBeforeDelegate(buffer, before) }
        }
        if (!started) play()
        var forwarded = false
        return try {
            val result = payload.write(buffer, encodedAccessUnitCount, presentationTimeUs, inspect(),
                { gate.fail(DigitalFailure.POLICY_CHANGED, SystemClock.elapsedRealtime()) }) {
                originalPts -> forwarded = true; delegate.write(buffer, encodedAccessUnitCount, originalPts)
            }
            publishEvidence()
            result
        } catch (_: RouteWriteRefused) {
            reportFailureOnce()
            if (!forwarded) refuseBeforeDelegate(buffer, before)
            throw AudioOutput.WriteException(AudioTrack.ERROR_INVALID_OPERATION, false)
        } catch (error: AudioOutput.WriteException) {
            gate.fail(DigitalFailure.PHYSICAL_WRITE_FAILED, SystemClock.elapsedRealtime())
            publishEvidence(); reportFailureOnce()
            throw AudioOutput.WriteException(error.errorCode, false)
        }
    }
    @Synchronized override fun setVolume(volume: Float) {
        if (plan.transport != DigitalTransport.PLATFORM_PCM && volume < 1f) {
            gate.fail(DigitalFailure.ATTENUATION_UNAVAILABLE, SystemClock.elapsedRealtime())
            reportFailureOnce()
            delegate.pause()
        } else delegate.setVolume(volume)
    }
    @Synchronized override fun setPreferredDevice(device: android.media.AudioDeviceInfo?) {
        if (device == null || DigitalDeviceIdentity.from(device) != plan.route.requested) {
            gate.fail(DigitalFailure.ROUTE_INVALIDATED, SystemClock.elapsedRealtime()); reportFailureOnce()
        } else delegate.setPreferredDevice(device)
    }
    @Synchronized override fun flush() { handler.removeCallbacks(deadline); payload.flush(); started = false; gate.pause(); delegate.flush() }
    @Synchronized override fun release() {
        if (!released.compareAndSet(false, true)) return
        handler.removeCallbacks(deadline)
        val detachFailure=runCatching { surface.detach() }.exceptionOrNull()
        lease.beginRetirement(plan.generation, openToken)
        handler.postDelayed(retirementDeadline, 5_000)
        try { delegate.release() } finally {
            if(detachFailure!=null) { gate.fail(DigitalFailure.RETIREMENT_UNRESOLVED,SystemClock.elapsedRealtime()); reportFailureOnce() }
        }
    }
}
