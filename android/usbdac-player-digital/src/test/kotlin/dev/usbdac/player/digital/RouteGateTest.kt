package dev.usbdac.player.digital

import android.media.AudioDeviceInfo
import android.media.AudioFormat
import dev.usbdac.player.DigitalOutputLeaseAttempt
import org.junit.Assert.*
import org.junit.Test

class RouteGateTest {
    private val id = DigitalDeviceIdentity(7, AudioDeviceInfo.TYPE_HDMI, "port")
    private val route = DigitalRouteSnapshot(4, id, "receiver", 34, 0, emptyList(), "test")
    private fun plan(mode: RouteConfirmation = RouteConfirmation.STRICT_BEFORE_PAYLOAD) = DigitalPlaybackPlan(
        4, route, mode, DigitalTransport.PLATFORM_ENCODED, AudioFormat.ENCODING_AC3, 48000, 12, "audio/ac3")
    @Test fun strictWaitsForConfirmationAndFailsOnRouteLoss() {
        val gate = RouteGate(plan(), { 4 })
        gate.play(100)
        assertEquals(RouteGate.Decision.WAIT, gate.check(null, 101))
        assertEquals(RouteGate.Decision.ALLOW, gate.check(id, 102))
        gate.accepted(8)
        assertEquals(8, gate.acceptedBytes)
        assertEquals(RouteGate.Decision.FAIL, gate.check(null, 103))
        assertEquals(DigitalFailure.ROUTE_MISMATCH, gate.failure)
        assertEquals(RouteGate.Decision.FAIL, gate.check(id, 104))
    }
    @Test fun pausedTimeDoesNotAdvanceDeadlineAndGenerationCannotRebind() {
        var generation = 4L
        val gate = RouteGate(plan(), { generation })
        gate.play(0); gate.pause()
        assertEquals(RouteGate.Decision.WAIT, gate.check(null, 1000))
        gate.play(1000)
        assertEquals(RouteGate.Decision.WAIT, gate.check(null, 1199))
        assertEquals(RouteGate.Decision.FAIL, gate.check(null, 1200))
        assertEquals(DigitalFailure.ROUTE_UNVERIFIED, gate.failure)
        val second = RouteGate(plan(), { generation }); second.play(0); generation++
        assertEquals(RouteGate.Decision.FAIL, second.check(id, 1))
        assertEquals(DigitalFailure.ROUTE_INVALIDATED, second.failure)
    }
    @Test fun observationalModeAndExclusiveRetirementRemainExplicit() {
        val gate = RouteGate(plan(RouteConfirmation.OBSERVATIONAL), { 4 }); gate.play(0)
        assertEquals(RouteGate.Decision.ALLOW, gate.check(null, 1))
        val bridge = object : DigitalLeaseBridge {
            var active: Pair<Long, Long>? = null
            var retiring = false
            override fun acquire(planGeneration: Long, openToken: Long): DigitalOutputLeaseAttempt {
                if (active != null) return if (retiring && active?.first == planGeneration)
                    DigitalOutputLeaseAttempt.WAITING_RETIREMENT else DigitalOutputLeaseAttempt.UNAVAILABLE
                active = planGeneration to openToken; retiring = false; return DigitalOutputLeaseAttempt.ACQUIRED
            }
            override fun isRetiring(planGeneration: Long) = retiring && active?.first == planGeneration
            override fun beginRetirement(planGeneration: Long, openToken: Long) { if (active == (planGeneration to openToken)) retiring = true }
            override fun onReleased(planGeneration: Long, openToken: Long) { if (retiring && active == (planGeneration to openToken)) active = null }
            override fun abandonUnopened(planGeneration: Long, openToken: Long) { if (active == (planGeneration to openToken)) active = null }
            override fun isCurrent(planGeneration: Long, openToken: Long) = active == (planGeneration to openToken) && !retiring
        }
        val lease = DigitalLease(bridge); val first = (lease.acquire(4) as DigitalLease.Acquisition.Acquired).token; lease.beginRetirement(4, first)
        assertEquals(DigitalLease.Acquisition.WaitingRetirement, lease.acquire(4)); lease.released(4, first + 1)
        assertEquals(DigitalLease.Acquisition.WaitingRetirement, lease.acquire(4))
        lease.released(4, first); val next = (lease.acquire(4) as DigitalLease.Acquisition.Acquired).token; assertNotEquals(first, next)
        assertTrue(lease.isCurrent(4, next))
        lease.released(4, first); assertTrue(lease.isCurrent(4, next))
    }
    @Test fun profileNeverCrossProductsOrTreatsMissingAsProof() {
        val ac3 = DigitalProfile(5, setOf(48000), setOf(12), emptySet(), 0, "test")
        assertTrue(ac3.proves(5, 48000, 12))
        assertFalse(ac3.proves(5, 96000, 12)); assertFalse(ac3.proves(5, 48000, 3))
        assertFalse(ac3.copy(sampleRates = emptySet()).proves(5, 48000, 12))
    }
    @Test fun lateFirstMatchIsRefusedButAnAlreadyConfirmedRouteMayContinue() {
        val late = RouteGate(plan(), { 4 }); late.play(100)
        assertEquals(RouteGate.Decision.FAIL, late.check(id, 300))
        assertEquals(DigitalFailure.ROUTE_UNVERIFIED, late.failure)
        late.play(301); assertEquals(RouteGate.Decision.FAIL, late.check(id, 302))
        val confirmed = RouteGate(plan(), { 4 }); confirmed.play(100)
        assertEquals(RouteGate.Decision.ALLOW, confirmed.check(id, 101))
        assertEquals(RouteGate.Decision.ALLOW, confirmed.check(id, 1000))
    }
    @Test fun localPauseAndFlushDoNotMutateApplicationIntent() {
        val intent = DigitalPlaybackIntent(true)
        val gate = RouteGate(plan(), { 4 }); gate.play(0); gate.pause()
        assertTrue(intent.isPlaying())
        gate.play(500)
        assertEquals(RouteGate.Decision.ALLOW, gate.check(id, 501))
        intent.setPlaying(false); assertFalse(intent.isPlaying())
    }
}
