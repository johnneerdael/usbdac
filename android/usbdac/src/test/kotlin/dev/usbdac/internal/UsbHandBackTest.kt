package dev.usbdac.internal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The claim set and the release set of a session (LIFE-2): which interfaces a session takes
 * from Android, and the order in which it gives them, and every other interface of the audio
 * function, back.
 */
class UsbHandBackTest {
    private val audio = 1
    private val vendor = 0xff

    private fun control(id: Int) = InterfaceInfo(id, 0, audio, 0x01, false)
    private fun idle(id: Int, cls: Int = audio) = InterfaceInfo(id, 0, cls, 0x02, false)
    private fun playback(id: Int, alt: Int = 1) = InterfaceInfo(id, alt, audio, 0x02, true)
    private fun capture(id: Int, alt: Int = 1) = InterfaceInfo(id, alt, audio, 0x02, false, true)
    private fun midi(id: Int, cls: Int = audio) = InterfaceInfo(id, 0, cls, 0x03, false)
    private fun hid(id: Int) = InterfaceInfo(id, 0, 3, 0, false, true)

    /** A USB-C headset dongle: playback, a microphone, MIDI and HID buttons. */
    private val headset = listOf(
        control(0), idle(1), playback(1), playback(1, 2), idle(2), capture(2), midi(3), hid(4),
    )

    /** Every interface still bound to the torn-down snd-usb-audio card. */
    private val alsa: (Int) -> InterfaceDriver = { InterfaceDriver.Bound("snd-usb-audio") }

    private fun skip(id: Int, reason: String) = HandBackStep.Skip(id, reason)
    private fun reset(id: Int) = HandBackStep.Reset(id)
    private fun release(id: Int) = HandBackStep.Release(id)
    private fun detach(id: Int) = HandBackStep.Detach(id)
    private fun releaseDetached(id: Int) = HandBackStep.ReleaseDetached(id)

    @Test
    fun aPlaybackSessionClaimsOnlyControlAndPlayback() {
        val plan = planClaims(headset)!!
        assertEquals(listOf(0, 1), plan.allIds)
    }

    @Test
    fun aPlaybackSessionGivesBackTheMicrophoneAndMidiBeforeItsAudioControl() {
        val steps = planHandBack(claimed = listOf(control(0), idle(1)), active = headset, driverOf = alsa)
        assertEquals(
            listOf(reset(1), release(1), detach(2), detach(3), releaseDetached(2), releaseDetached(3), release(0)),
            steps,
        )
    }

    @Test
    fun aCaptureSessionGivesBackPlaybackAndMidi() {
        val plan = planCaptureClaims(headset, listOf(0), listOf(2))!!
        assertEquals(listOf(0, 2), plan.allIds)
        val steps = planHandBack(claimed = listOf(control(0), idle(2)), active = headset, driverOf = alsa)
        assertEquals(
            listOf(reset(2), release(2), detach(1), detach(3), releaseDetached(1), releaseDetached(3), release(0)),
            steps,
        )
    }

    // CAP2-1: a standalone capture also claims the rest of its audio function, so it may change a
    // clock the function shares with playback; the AudioControl claim already took them from Android.
    private fun take(id: Int, force: Boolean) = FunctionClaimStep.Claim(id, force)
    private fun leave(id: Int, reason: String) = FunctionClaimStep.Skip(id, reason)

    @Test
    fun aCaptureSessionClaimsTheRestOfItsAudioFunction() {
        val plan = planCaptureClaims(headset, listOf(0), listOf(2))!!
        // The native preflight names the function's playback and MIDI interfaces; both are still
        // bound to the torn-down card, so they are taken from it (force).
        assertEquals(listOf(take(1, true), take(3, true)), planCaptureFunctionClaims(headset, listOf(1, 3), plan.allIds, alsa))
        // Never a non-audio interface, one already claimed, or one Android does not list.
        assertEquals(listOf(take(1, true)), planCaptureFunctionClaims(headset, listOf(4, 2, 1, 1, 9), plan.allIds, alsa))
        // An older native library sends no list: the claim set is the one before CAP2-1.
        assertEquals(emptyList<FunctionClaimStep>(), planCaptureFunctionClaims(headset, emptyList(), plan.allIds, alsa))
    }

    @Test
    fun aCaptureSessionForcesOnlyTheStaleSndUsbAudioBinding() {
        val plan = planCaptureClaims(headset, listOf(0), listOf(2))!!
        // Held by another usbfs connection (possibly another app's) or another driver: left alone.
        val drivers = mapOf(
            1 to InterfaceDriver.Bound("usbfs"),
            3 to InterfaceDriver.Bound("snd-usb-midi"),
        )
        assertEquals(
            listOf(leave(1, "held by usbfs"), leave(3, "held by snd-usb-midi")),
            planCaptureFunctionClaims(headset, listOf(1, 3), plan.allIds) { drivers.getValue(it) },
        )
        // No driver bound: claimed without force, which cannot disconnect anyone.
        assertEquals(
            listOf(take(1, false), take(3, false)),
            planCaptureFunctionClaims(headset, listOf(1, 3), plan.allIds) { InterfaceDriver.Unbound },
        )
        // The driver cannot be read (a build that refuses USBDEVFS_GETDRIVER, or the call threw):
        // skipped, since a force claim would disconnect whatever holds it.
        assertEquals(
            listOf(leave(1, "driver unknown: refused"), leave(3, "driver unknown: refused")),
            planCaptureFunctionClaims(headset, listOf(1, 3), plan.allIds) { InterfaceDriver.Unknown("refused") },
        )
        val thrown = planCaptureFunctionClaims(headset, listOf(1), plan.allIds) { error("GETDRIVER refused") }
        assertEquals(1, thrown.size)
        assertTrue(thrown.single() is FunctionClaimStep.Skip)
    }

    /**
     * A full ADC3 (UAC3) function: AudioControl 0, playback 1 and capture 2 on one clock, MIDI 3,
     * HID 4 outside the IAD. The native preflight now names [1, 3] for UAC3 as for UAC2; the plan
     * keeps the same USBDEVFS_GETDRIVER gate and the same LIFE-2 hand-back.
     */
    private val uac3Function = listOf(
        control(0), idle(1), playback(1), idle(2), capture(2), midi(3), hid(4),
    )

    @Test
    fun aUac3CaptureSessionClaimsTheRestOfItsAudioFunctionUnderTheSameGate() {
        val plan = planCaptureClaims(uac3Function, listOf(0), listOf(2))!!
        assertEquals(listOf(0, 2), plan.allIds)
        assertEquals(listOf(take(1, true), take(3, true)), planCaptureFunctionClaims(uac3Function, listOf(1, 3), plan.allIds, alsa))
        assertEquals(
            listOf(take(1, false), leave(3, "held by usbfs")),
            planCaptureFunctionClaims(uac3Function, listOf(1, 3, 4), plan.allIds) {
                if (it == 1) InterfaceDriver.Unbound else InterfaceDriver.Bound("usbfs")
            },
        )
        assertEquals(
            listOf(leave(1, "driver unknown: refused")),
            planCaptureFunctionClaims(uac3Function, listOf(1), plan.allIds) { InterfaceDriver.Unknown("refused") },
        )
        // Claimed after the base claims, handed back (reset, release) before AudioControl.
        val steps = planHandBack(claimed = listOf(control(0), idle(2), idle(1), midi(3)), active = uac3Function, driverOf = alsa)
        assertEquals(listOf(release(3), reset(1), release(1), reset(2), release(2), release(0)), steps)
    }

    @Test
    fun aCaptureSessionOwningItsFunctionGivesItBackBeforeAudioControl() {
        // claimFunctionInterfaces appends 1 and 3 after the base capture claims 0 and 2.
        val steps = planHandBack(claimed = listOf(control(0), idle(2), idle(1), midi(3)), active = headset, driverOf = alsa)
        assertEquals(listOf(release(3), reset(1), release(1), reset(2), release(2), release(0)), steps)
    }

    @Test
    fun aDuplexSessionOwnsEveryStreamAndGivesBackOnlyMidi() {
        val steps = planHandBack(claimed = listOf(control(0), idle(1), idle(2)), active = headset, driverOf = alsa)
        assertEquals(
            listOf(reset(2), release(2), reset(1), release(1), detach(3), releaseDetached(3), release(0)),
            steps,
        )
    }

    @Test
    fun anImplicitFeedbackClaimIsReleasedFirstAsBefore() {
        // claimOptional appends the IN interface after the base claims.
        val steps = planHandBack(claimed = listOf(control(0), idle(1), idle(2)), active = headset.filterNot { it.id == 3 }, driverOf = alsa)
        assertEquals(listOf(reset(2), release(2), reset(1), release(1), release(0)), steps)
    }

    @Test
    fun aDeviceWithOnlyControlAndPlaybackKeepsTheOriginalOrder() {
        val dac = listOf(control(0), idle(1), playback(1))
        assertEquals(listOf(reset(1), release(1), release(0)), planHandBack(listOf(control(0), idle(1)), dac, alsa))
    }

    @Test
    fun aVendorRoutingInterfaceClaimedAfterControlIsStillReleasedBeforeIt() {
        val scarlett = InterfaceInfo(3, 0, vendor, 0, false)
        val dac = listOf(control(0), idle(1), playback(1), scarlett)
        assertEquals(
            listOf(reset(1), release(1), reset(3), release(3), release(0)),
            planHandBack(listOf(control(0), scarlett, idle(1)), dac, alsa),
        )
    }

    @Test
    fun vendorClassStreamingAndMidiInterfacesAreGivenBackAsAlsaBindsThem() {
        // card.c snd_usb_create_stream binds AUDIO or VENDOR_SPEC class with subclass 2 or 3.
        val device = listOf(control(0), idle(1), playback(1), idle(2, vendor), midi(3, vendor),
            InterfaceInfo(4, 0, vendor, 0, false), hid(5))
        assertEquals(
            listOf(reset(1), release(1), detach(2), detach(3), releaseDetached(2), releaseDetached(3), release(0)),
            planHandBack(listOf(control(0), idle(1)), device, alsa),
        )
    }

    @Test
    fun anotherAudioControlOfTheCardIsDetachedBeforeAnyAudioControlIsReprobed() {
        // Two functions on one card: the capture session claims only the owning AudioControl.
        val device = listOf(control(0), idle(1), playback(1), control(4), idle(5), capture(5))
        assertEquals(
            listOf(reset(5), release(5), detach(0), detach(1), releaseDetached(1), releaseDetached(0), release(4)),
            planHandBack(listOf(control(4), idle(5)), device, alsa),
        )
    }

    @Test
    fun withoutAnAudioControlOrVendorPcmClaimNothingElseIsTouched() {
        val pioneer = listOf(InterfaceInfo(0, 0, vendor, 0, false), InterfaceInfo(0, 1, vendor, 0, true, true), midi(1))
        assertEquals(listOf(reset(0), release(0)), planHandBack(listOf(pioneer[0]), pioneer, alsa))
    }

    // LIFE2-4: snd-usb-audio's quirks table binds a USB_DEVICE_VENDOR_SPEC interface as a card
    // primary (card.c:1303-1304, quirks-table.h:20-26), so force-claiming the vendor PCM interface
    // tears the card down just as an AudioControl claim does.
    private val pioneerWithMidi = listOf(
        InterfaceInfo(0, 0, vendor, 0, false), InterfaceInfo(0, 1, vendor, 0, true, true),
        control(1), midi(2), InterfaceInfo(3, 0, vendor, 0, false), hid(4),
    )

    @Test
    fun aVendorPcmSessionGivesBackTheRestOfTheCardBeforeItsVendorInterface() {
        val plan = planVendorPcmClaims(pioneerWithMidi, 0x2b73, 0x001e)!!
        assertEquals(setOf(0), plan.vendorPrimaryIds)
        val steps = planHandBack(listOf(pioneerWithMidi[0]), pioneerWithMidi, plan.vendorPrimaryIds, alsa)
        // The MIDI secondary is freed first, then the other primaries (AudioControl and the
        // second vendor interface), and the session's own vendor interface goes last.
        assertEquals(
            listOf(detach(1), detach(2), detach(3), releaseDetached(2), releaseDetached(1), releaseDetached(3),
                reset(0), release(0)),
            steps,
        )
    }

    @Test
    fun aDjmS11SessionGivesBackItsStreamsBeforeTheMixerCardInterface() {
        // quirks-table.h:3616-3682 is a USB_DEVICE composite: snd-usb-audio builds the card on
        // the standard mixer, interface 0, and claims 1-5 into it (quirks.c:37-72). The session
        // claims 0 (which tears the card down, card.c:1103-1130), then 1 and 2.
        val s11 = listOf(
            InterfaceInfo(0, 0, vendor, 0, false),
            InterfaceInfo(1, 0, vendor, 0, false), InterfaceInfo(1, 1, vendor, 0, true),
            InterfaceInfo(2, 0, vendor, 0, false), InterfaceInfo(2, 1, vendor, 0, false, true),
            control(3), midi(4, vendor), hid(5),
        )
        val plan = planVendorPcmClaims(s11, 0x2b73, 0x0037)!!
        val claimed = plan.allIds.map { id -> s11.first { it.id == id && it.alternateSetting == 0 } }
        assertEquals(listOf(0, 1, 2), claimed.map { it.id })
        // The ignored AudioControl and the MIDI secondary, left bound to the torn-down card, are
        // freed first; HID is never asked about. Then the streams go back, input first, each reset
        // to alternate 0, and the mixer interface goes last, as AudioControl does (a vendor-class
        // interface is reset to alternate 0 like any other, as the Scarlett routing one is).
        assertEquals(
            listOf(detach(3), detach(4), releaseDetached(4), releaseDetached(3),
                reset(2), release(2), reset(1), release(1), reset(0), release(0)),
            planHandBack(claimed, s11, plan.vendorPrimaryIds, alsa),
        )
        // Only what snd-usb-audio holds is taken: another app's MIDI and an unreadable answer are left.
        val drivers = mapOf(3 to InterfaceDriver.Unknown("refused"), 4 to InterfaceDriver.Bound("usbfs"))
        assertEquals(
            listOf(skip(3, "driver unknown: refused"), skip(4, "held by usbfs"),
                reset(2), release(2), reset(1), release(1), reset(0), release(0)),
            planHandBack(claimed, s11, plan.vendorPrimaryIds) { drivers.getValue(it) },
        )
    }

    @Test
    fun aVendorPcmSessionTakesOnlyWhatSndUsbAudioHolds() {
        val drivers = mapOf(
            1 to InterfaceDriver.Bound("snd-usb-audio"),
            2 to InterfaceDriver.Bound("usbfs"),
            3 to InterfaceDriver.Unbound,
        )
        assertEquals(
            listOf(detach(1), skip(2, "held by usbfs"), skip(3, "no driver bound"), releaseDetached(1),
                reset(0), release(0)),
            planHandBack(listOf(pioneerWithMidi[0]), pioneerWithMidi, setOf(0)) { drivers.getValue(it) },
        )
    }

    @Test
    fun aStandardPlanHasNoVendorPrimaries() {
        assertEquals(emptySet<Int>(), planClaims(headset)!!.vendorPrimaryIds)
    }

    @Test
    fun onlyAnInterfaceSndUsbAudioHoldsIsTaken() {
        // MIDI 3 is held by another process's usbfs connection, HID is never asked about,
        // and the microphone 2 is bound to the torn-down card.
        val asked = mutableListOf<Int>()
        val steps = planHandBack(listOf(control(0), idle(1)), headset) { id ->
            asked += id
            if (id == 3) InterfaceDriver.Bound("usbfs") else InterfaceDriver.Bound("snd-usb-audio")
        }
        assertEquals(listOf(2, 3), asked)
        assertEquals(
            listOf(reset(1), release(1), detach(2), skip(3, "held by usbfs"), releaseDetached(2), release(0)),
            steps,
        )
    }

    @Test
    fun anUnboundOtherDriverOrUnknownInterfaceIsLeftAlone() {
        val device = listOf(control(0), idle(1), playback(1), idle(2), capture(2), midi(3), midi(4), control(5))
        val drivers = mapOf(
            2 to InterfaceDriver.Unbound,
            3 to InterfaceDriver.Bound("snd-usb-audio-midi"),
            4 to InterfaceDriver.Unknown("Permission denied (os error 13)"),
            5 to InterfaceDriver.Unknown("interface number out of range"),
        )
        assertEquals(
            listOf(reset(1), release(1), skip(2, "no driver bound"), skip(3, "held by snd-usb-audio-midi"),
                skip(4, "driver unknown: Permission denied (os error 13)"),
                skip(5, "driver unknown: interface number out of range"), release(0)),
            planHandBack(listOf(control(0), idle(1)), device) { drivers.getValue(it) },
        )
    }

    @Test
    fun aDriverLookupThatThrowsIsUnknown() {
        val steps = planHandBack(listOf(control(0), idle(1)), headset) { id ->
            if (id == 2) throw UnsatisfiedLinkError("no libusbdac") else InterfaceDriver.Bound("snd-usb-audio")
        }
        assertEquals(
            listOf(reset(1), release(1), skip(2, "driver unknown: java.lang.UnsatisfiedLinkError: no libusbdac"),
                detach(3), releaseDetached(3), release(0)),
            steps,
        )
    }

    @Test
    fun theNativeDriverAnswerIsParsedStrictly() {
        assertEquals(InterfaceDriver.Bound("snd-usb-audio"), parseInterfaceDriver("driver:snd-usb-audio"))
        assertEquals(InterfaceDriver.Bound("usbfs"), parseInterfaceDriver("driver:usbfs"))
        assertEquals(InterfaceDriver.Unbound, parseInterfaceDriver("none"))
        assertEquals(InterfaceDriver.Unknown("Permission denied (os error 13)"), parseInterfaceDriver("error:Permission denied (os error 13)"))
        assertEquals(InterfaceDriver.Unknown("unrecognised answer: snd-usb-audio"), parseInterfaceDriver("snd-usb-audio"))
    }

    @Test
    fun skippedAndFailedDetachesAreLoggedWithTheirReason() {
        val io = FakeIo(detachFails = setOf(2))
        val logged = mutableListOf<String>()
        val failures = runHandBack(listOf(detach(2), skip(3, "held by usbfs"), releaseDetached(2), release(0)), io, logged::add)
        assertTrue(failures.isEmpty())
        assertEquals(
            listOf("could not take USB interface 2 from snd-usb-audio; it may stay missing from Android until replug",
                "left USB interface 3 alone: held by usbfs"),
            logged,
        )
    }

    @Test
    fun anUncheckedHandBackLogsEveryFailure() {
        val io = FakeIo(releaseFails = setOf(3, 0))
        val logged = mutableListOf<String>()
        releaseLogged(listOf(reset(1), release(1), detach(3), releaseDetached(3), release(0)), io, logged::add)
        assertEquals(listOf("could not give USB interface 3 back to Android", "could not release USB interface 0"), logged)
    }

    @Test
    fun aMissingDetachSkipsItsReleaseAndIsNotAFailure() {
        val io = FakeIo(detachFails = setOf(2))
        val failures = runHandBack(
            listOf(reset(1), release(1), detach(2), detach(3), releaseDetached(2), releaseDetached(3), release(0)), io,
        )
        assertTrue(failures.isEmpty())
        assertEquals(listOf("reset 1", "release 1", "detach 2", "detach 3", "release 3", "release 0"), io.calls)
    }

    @Test
    fun everyStepRunsAndEveryOwnedFailureIsReported() {
        val io = FakeIo(resetFails = setOf(1), releaseFails = setOf(3, 0), throwOn = setOf("release 1"))
        val failures = runHandBack(
            listOf(reset(1), release(1), detach(3), releaseDetached(3), release(0)), io,
        )
        assertEquals(listOf("reset 1", "release 1", "detach 3", "release 3", "release 0"), io.calls)
        assertEquals(4, failures.size)
        assertEquals(
            listOf("could not reset USB interface 1", "could not release USB interface 1",
                "could not give USB interface 3 back to Android", "could not release USB interface 0"),
            failures.map { it.detail },
        )
    }

    private class FakeIo(
        val resetFails: Set<Int> = emptySet(),
        val releaseFails: Set<Int> = emptySet(),
        val detachFails: Set<Int> = emptySet(),
        val throwOn: Set<String> = emptySet(),
    ) : HandBackIo {
        val calls = mutableListOf<String>()
        private fun call(name: String, id: Int, fails: Set<Int>): Boolean {
            calls += "$name $id"
            if ("$name $id" in throwOn) throw IllegalStateException("$name $id")
            return id !in fails
        }
        override fun reset(id: Int) = call("reset", id, resetFails)
        override fun release(id: Int) = call("release", id, releaseFails)
        override fun detach(id: Int) = call("detach", id, detachFails)
    }
}
