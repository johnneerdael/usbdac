package dev.usbdac.player.runtime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SelectedAudioVerdictTest {
    @Test fun offeredAudioRefusalRequiresSelectedModeAndNoOtherOutcome() {
        fun verdict(mode: Boolean = true, settled: Boolean = true, item: Boolean = true, error: Boolean = false,
            offered: Boolean = true, selected: Boolean = false, committed: Boolean = false) =
            SelectedAudioVerdict.noCompatibleTrack(mode, settled, item, error, offered, selected, committed)
        assertTrue(verdict())
        assertFalse(verdict(mode = false))
        assertFalse(verdict(settled = false))
        assertFalse(verdict(item = false))
        assertFalse(verdict(error = true))
        assertFalse(verdict(offered = false))
        assertFalse(verdict(selected = true))
        assertFalse(verdict(committed = true))
    }
}
