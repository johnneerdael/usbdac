package dev.usbdac.player.digital

import android.media.AudioTrack
import org.junit.Assert.*
import org.junit.Test

class RetirementProofTest {
    @Test fun onlyObservedUninitializedTrackProvesRelease() {
        assertTrue(RetirementProof.provesReleased(AudioTrack.STATE_UNINITIALIZED))
        assertFalse(RetirementProof.provesReleased(AudioTrack.STATE_INITIALIZED))
        assertFalse(RetirementProof.provesReleased(null))
    }
}
