package dev.usbdac.player.iec

import org.junit.Assert.*
import org.junit.Test

class IecSessionSelectionTest {
    @Test fun acceptsGeneratedInitialSessionAndRefusesLaterChange() {
        val selection=IecSessionSelection()
        assertTrue(selection.update(42)); assertEquals(42,selection.freeze()); assertTrue(selection.observed(42))
        assertTrue(selection.update(42)); assertFalse(selection.update(43)); assertFalse(selection.update(-1))
    }
    @Test fun unsetLetsTrackReportGeneratedSessionThenFreezesIt() {
        val selection=IecSessionSelection()
        assertEquals(0,selection.freeze()); assertTrue(selection.observed(73)); assertTrue(selection.update(73))
        assertFalse(selection.update(0)); assertFalse(selection.observed(74))
    }
}
