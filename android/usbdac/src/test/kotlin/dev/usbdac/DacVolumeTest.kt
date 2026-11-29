package dev.usbdac

import dev.usbdac.internal.VolumeBackend
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.Executor

/** A DAC whose volume is a fraction; records every call. */
private class FakeBackend : VolumeBackend {
    val calls = mutableListOf<String>()
    var fraction = 0.5
    var muted: Boolean? = false
    var failNext: DacException? = null
    var original: Double? = -20.0
    var control: VolumeControlInfo? = null

    private fun state() = VolumeState(db = -80 + 80 * fraction, fraction = fraction, muted = muted)
    private fun check() {
        failNext?.let { failNext = null; throw it }
    }

    var failGet: DacException? = null

    override fun get(): VolumeState {
        calls += "get"; failGet?.let { throw it }; return state()
    }
    override fun setDb(db: Double): VolumeState {
        calls += "setDb($db)"; check(); fraction = (db + 80) / 80; return state()
    }
    override fun setFraction(fraction: Double): VolumeState {
        calls += "setFraction($fraction)"; check(); this.fraction = fraction; return state()
    }
    override fun step(direction: Int, steps: Int): VolumeState {
        calls += "step($direction,$steps)"; check(); fraction = (fraction + direction / steps.toDouble()).coerceIn(0.0, 1.0); return state()
    }
    override fun setMute(muted: Boolean): VolumeState {
        calls += "setMute($muted)"; check(); this.muted = muted; return state()
    }
    override fun originalDb() = original
    override fun handBack(): Boolean { calls += "handBack"; check(); return true }
    override fun control(): VolumeControlInfo? { calls += "control"; return control }
}

class DacVolumeTest {
    private val backend = FakeBackend()
    private val errors = mutableListOf<DacException>()
    private val inline = Executor { it.run() }
    private val startup = StartupVolumeReport(
        originalDb = listOf(0.0), appliedDb = listOf(-40.0), limitDb = 0.0,
        attenuated = true, clampedToMinimum = false, maxDb = -40.0,
    )

    private fun volume(executor: Executor = inline, hasMute: Boolean = true) = DacVolume(
        backend = backend,
        range = VolumeRange(-80.0, 0.0, 1.0),
        hasMute = hasMute,
        initial = VolumeState(-40.0, 0.5, false),
        startup = startup,
        executor = executor,
        onWriteFailed = { errors += it },
    )

    @Test
    fun theStartupReportIsWhatTheLibraryDidBeforeAnyStream() {
        val volume = volume()
        assertEquals(listOf(0.0), volume.startup.originalDb)
        assertEquals(listOf(-40.0), volume.startup.appliedDb)
        assertEquals("a host restoring a remembered level stays at or below this", 0.0, volume.startup.limitDb, 0.0)
        assertTrue(volume.startup.attenuated)
        // The state a UI starts from is the attenuated level, not the original.
        assertEquals(-40.0, volume.state.value.db, 0.0)
    }

    @Test
    fun theStateFollowsWhatTheDacReadsBack() {
        val volume = volume()
        assertEquals(0.5, volume.state.value.fraction, 0.0)
        volume.setFraction(0.25)
        assertEquals(0.25, volume.state.value.fraction, 0.0)
        volume.setDb(-8.0)
        assertEquals(0.9, volume.state.value.fraction, 1e-9)
    }

    @Test
    fun aFractionOutsideTheCurveIsClampedBeforeItIsWritten() {
        val volume = volume()
        volume.setFraction(1.7)
        volume.setFraction(-3.0)
        assertEquals(listOf("setFraction(1.0)", "setFraction(0.0)"), backend.calls)
    }

    @Test
    fun aSliderBurstWritesOnlyTheLastValue() {
        val executor = ManualExecutor()
        val volume = volume(executor)
        (1..50).forEach { volume.setFraction(it / 100.0) }
        executor.runAll()
        assertEquals(listOf("setFraction(0.5)"), backend.calls)
        assertEquals(0.5, volume.state.value.fraction, 0.0)
    }

    @Test
    fun stepsKeepTheirDirectionAndSize() {
        val volume = volume()
        volume.step(+7)
        volume.step(-3, steps = 8)
        assertEquals(listOf("step(1,16)", "step(-1,8)"), backend.calls)
    }

    @Test
    fun aDirectionOfZeroDoesNothingAndTheSizeIsKeptInRange() {
        val volume = volume()
        volume.step(0)
        volume.step(1, steps = 0)
        volume.step(1, steps = 9999)
        assertEquals(listOf("step(1,16)", "step(1,255)"), backend.calls)
    }

    @Test
    fun heldKeyPressesAreMergedAndAllApplied() {
        val executor = ManualExecutor()
        val volume = volume(executor)
        repeat(3) { volume.step(1) }
        executor.runAll()
        assertEquals(listOf("step(1,16)", "step(1,16)", "step(1,16)"), backend.calls)
        assertEquals(0.5 + 3 / 16.0, volume.state.value.fraction, 1e-9)
    }

    @Test
    fun aFailedWriteIsReportedAndTheStateIsKept() {
        val volume = volume()
        backend.failNext = DacException(DacErrorCode.CONTROL, "stall")
        volume.setFraction(0.9)
        assertEquals(1, errors.size)
        assertEquals(DacErrorCode.CONTROL, errors.single().code)
        assertEquals(0.5, volume.state.value.fraction, 0.0)
        volume.setFraction(0.8)
        assertEquals("the queue keeps working after a failure", 0.8, volume.state.value.fraction, 0.0)
    }

    @Test
    fun anUnexpectedFailureIsReportedAsUnknown() {
        val broken = object : VolumeBackend by backend {
            override fun setFraction(fraction: Double): VolumeState = throw RuntimeException("boom")
        }
        val failing = DacVolume(broken, VolumeRange(-80.0, 0.0, 1.0), true, VolumeState(-40.0, 0.5, false), startup, inline) { errors += it }
        failing.setFraction(0.1)
        assertEquals(DacErrorCode.UNKNOWN, errors.single().code)
        assertEquals(0.5, failing.state.value.fraction, 0.0)
    }

    @Test
    fun refreshReadsTheDacAndUpdatesTheState() {
        val volume = volume()
        backend.fraction = 0.75 // a physical knob
        assertEquals(0.5, volume.state.value.fraction, 0.0)
        assertEquals(0.75, volume.refresh().fraction, 0.0)
        assertEquals(0.75, volume.state.value.fraction, 0.0)
    }

    @Test
    fun handBackDropsPendingWritesFirst() {
        val executor = ManualExecutor()
        val volume = volume(executor)
        volume.setFraction(0.9)
        assertTrue(volume.handBack())
        executor.runAll()
        assertEquals(listOf("handBack"), backend.calls)
    }

    @Test
    fun theOriginalLevelComesFromTheDac() {
        val volume = volume()
        assertEquals(-20.0, volume.originalDb!!, 0.0)
        backend.original = null
        assertNull(volume.originalDb)
    }

    @Test
    fun afterCloseWritesAreIgnoredAndBlockingCallsRefuse() {
        val volume = volume()
        volume.close()
        volume.setFraction(0.2)
        volume.setMute(true)
        assertEquals(emptyList<String>(), backend.calls)
        try {
            volume.refresh()
            fail("refresh must refuse on a closed session")
        } catch (error: DacException) {
            assertEquals(DacErrorCode.INVALID_STATE, error.code)
        }
        try {
            volume.handBack()
            fail("handBack must refuse on a closed session")
        } catch (error: DacException) {
            assertEquals(DacErrorCode.INVALID_STATE, error.code)
        }
    }

    @Test
    fun muteIsWritten() {
        val volume = volume()
        volume.setMute(true)
        assertEquals(listOf("setMute(true)"), backend.calls)
        assertEquals(true, volume.state.value.muted)
        assertFalse(volume(hasMute = false).hasMute)
    }

    /**
     * VOL2-4 (second grounding pass): the native route is chosen per stream, so the handle follows
     * the control installed now: its range, its mute and its start-up report, and the level read
     * from it, rather than the route the idle discovery found when the session opened.
     */
    @Test
    fun theHandleFollowsTheRouteTheStreamInstalled() {
        val volume = volume()
        assertTrue(volume.available)
        val speaker = VolumeControlInfo(
            range = VolumeRange(-60.0, 0.0, 0.5),
            hasMute = false,
            startup = startup.copy(appliedDb = listOf(-60.0)),
        )
        backend.control = speaker
        backend.fraction = 0.25
        backend.calls.clear()
        volume.followRoute()
        assertEquals(listOf("control", "get"), backend.calls)
        assertEquals(speaker, volume.control.value)
        assertEquals(VolumeRange(-60.0, 0.0, 0.5), volume.range)
        assertFalse("a route with a unit that cannot mute has no mute", volume.hasMute)
        assertEquals(listOf(-60.0), volume.startup.appliedDb)
        assertEquals("the level of the route now in use", 0.25, volume.state.value.fraction, 0.0)
        // A stream whose terminal has no usable volume: the handle stays and says so.
        backend.control = null
        volume.followRoute()
        assertFalse(volume.available)
        assertNull(volume.control.value)
        assertEquals("the last route's range is kept for display", VolumeRange(-60.0, 0.0, 0.5), volume.range)
    }

    @Test
    fun aSessionWithoutAVolumeAtOpenGetsOneWhenAStreamFindsIt() {
        val created = followVolumeRoute(null, backend, inline) { errors += it }
        assertNull("no route, no handle", created)
        backend.control = VolumeControlInfo(VolumeRange(-80.0, 0.0, 1.0), true, startup)
        val volume = followVolumeRoute(null, backend, inline) { errors += it }!!
        assertTrue(volume.available)
        assertEquals(0.5, volume.state.value.fraction, 0.0)
        assertEquals(startup, volume.startup)
        // Once made, the same handle follows later routes.
        backend.control = null
        assertSame(volume, followVolumeRoute(volume, backend, inline) { errors += it })
        assertFalse(volume.available)
    }

    @Test
    fun aVolumeChangeTheDacReportedUpdatesTheState() {
        val volume = volume()
        volume.observe(VolumeState(-12.0, 0.85, true))
        assertEquals(VolumeState(-12.0, 0.85, true), volume.state.value)
        volume.close()
        volume.observe(VolumeState(-1.0, 0.99, false))
        assertEquals("a closed handle keeps its last state", -12.0, volume.state.value.db, 0.0)
    }

    /**
     * VOL2-4 residual: a route change whose level read fails must not leave the old route's level
     * on show, which may be quieter than the new route plays. [DacVolume.state] goes to the new
     * route's loudest level (an upper bound, muted unknown) and [DacVolume.knownState] is `null`
     * until a level is read again.
     */
    @Test
    fun aRouteChangeWhoseReadFailsIsNeverShownQuieterThanItMayBe() {
        val volume = volume()
        assertEquals(VolumeState(-40.0, 0.5, false), volume.knownState.value)
        val louder = VolumeControlInfo(VolumeRange(-60.0, -6.0, 0.5), true, startup)
        backend.control = louder
        backend.failGet = DacException(DacErrorCode.CONTROL, "stall")
        volume.followRoute()
        assertEquals(louder, volume.control.value)
        assertNull("the level of the route in use is unknown", volume.knownState.value)
        assertEquals("never quieter than the route can play", -6.0, volume.state.value.db, 0.0)
        assertEquals(1.0, volume.state.value.fraction, 0.0)
        assertNull(volume.state.value.muted)
        // A read brings it back.
        backend.failGet = null
        backend.fraction = 0.25
        assertEquals(0.25, volume.refresh().fraction, 0.0)
        assertEquals(volume.state.value, volume.knownState.value)
    }

    @Test
    fun aWriteOrAReportedChangeMakesTheLevelKnownAgain() {
        val volume = volume()
        backend.control = VolumeControlInfo(VolumeRange(-60.0, 0.0, 0.5), true, startup)
        backend.failGet = DacException(DacErrorCode.CONTROL, "stall")
        volume.followRoute()
        assertNull(volume.knownState.value)
        volume.setFraction(0.3)
        assertEquals(0.3, volume.knownState.value!!.fraction, 0.0)
        volume.followRoute()
        assertNull(volume.knownState.value)
        volume.observe(VolumeState(-12.0, 0.85, true))
        assertEquals(VolumeState(-12.0, 0.85, true), volume.knownState.value)
    }

    /**
     * VOL-10 (whole-Low-wave review): the DAC reported a change and the native re-read failed. The
     * native side forgot its level and sends VOLUME_LEVEL_UNKNOWN (type 10); the handle must not
     * keep the older level, which may be quieter than the DAC now plays.
     */
    @Test
    fun aReportedChangeWhoseReadFailedShowsTheUpperBoundAndNoKnownLevel() {
        val volume = volume()
        volume.observe(VolumeState(-50.0, 0.4, false))
        val published = sessionDeviceEvent(10, -1, 0.0, """{"db":0.0,"fraction":1.0,"muted":null}""", volume)
        assertNull("not published as a level that was read", published)
        assertNull(volume.knownState.value)
        assertEquals(VolumeState(0.0, 1.0, null), volume.state.value)
        // A read makes it known again.
        assertEquals(volume.refresh(), volume.knownState.value)
        // A plain volume change is still published and observed.
        val changed = sessionDeviceEvent(4, 0, -12.0, """{"db":-12.0,"fraction":0.85,"muted":false}""", volume)
        assertEquals(DacEvent.VolumeChanged(VolumeState(-12.0, 0.85, false)), changed)
        assertEquals(VolumeState(-12.0, 0.85, false), volume.knownState.value)
    }

    @Test
    fun noRouteMeansNoKnownLevel() {
        val volume = volume()
        backend.control = null
        volume.followRoute()
        assertNull(volume.knownState.value)
    }

    @Test
    fun aHandleMadeAfterAStreamKeepsItsRouteWhenTheFirstReadFails() {
        backend.control = VolumeControlInfo(VolumeRange(-70.0, -3.0, 1.0), true, startup)
        backend.failGet = DacException(DacErrorCode.CONTROL, "stall")
        val volume = followVolumeRoute(null, backend, inline) { errors += it }!!
        assertTrue(volume.available)
        assertNull(volume.knownState.value)
        assertEquals(-3.0, volume.state.value.db, 0.0)
    }

    @Test
    fun aClosedHandleNoLongerFollows() {
        val volume = volume()
        volume.close()
        backend.control = null
        volume.followRoute()
        assertEquals(emptyList<String>(), backend.calls)
        assertTrue(volume.available)
    }
}
