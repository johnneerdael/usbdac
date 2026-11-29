package dev.usbdac.validator

import androidx.media3.common.C
import org.junit.Assert.*
import org.junit.Test

class NegativeTrackEvidenceTest {
    @Test fun onlyActualUnsupportedUnselectedThreeChannelTrackQualifies() {
        val unsupported = NegativeTrack(3, C.FORMAT_UNSUPPORTED_SUBTYPE, false, "audio/raw")
        assertTrue(NegativeTrackEvidence.unsupportedAndUnselected(listOf(unsupported)))
        assertFalse(NegativeTrackEvidence.unsupportedAndUnselected(emptyList()))
        assertFalse(NegativeTrackEvidence.unsupportedAndUnselected(listOf(unsupported.copy(channels = 2))))
        assertFalse(NegativeTrackEvidence.unsupportedAndUnselected(listOf(unsupported.copy(selected = true))))
        assertFalse(NegativeTrackEvidence.unsupportedAndUnselected(listOf(unsupported.copy(support = C.FORMAT_HANDLED))))
        assertFalse(NegativeTrackEvidence.unsupportedAndUnselected(listOf(unsupported, NegativeTrack(2, C.FORMAT_HANDLED, true, "audio/raw"))))
    }
}
