package dev.usbdac.player

import org.junit.Assert.*
import org.junit.Test

class DigitalModePolicyTest {
    @Test fun digitalMixedRouteRequiresAnArbitratingNativeComposition() {
        validateOutputComponents(true, false, false, false)
        validateOutputComponents(true, true, false, false)
        validateOutputComponents(true, true, true, false)
        validateOutputComponents(true, true, false, true)
        for (combination in listOf(Triple(false, true, false), Triple(false, false, true))) {
            try { validateOutputComponents(true, combination.first, combination.second, combination.third); fail("Expected conflicting output rejection") }
            catch (_: IllegalArgumentException) { }
        }
        validateOutputComponents(false, true, true, false)
        validateOutputComponents(true, true, false, false, true)
        for ((supplied, sdk) in listOf(true to false, false to true)) {
            try { validateOutputComponents(true, true, supplied, sdk, true); fail("Expected IEC owner conflict") }
            catch (_: IllegalArgumentException) { }
        }
    }
}
