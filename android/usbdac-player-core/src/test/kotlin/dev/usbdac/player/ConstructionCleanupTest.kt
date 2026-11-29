package dev.usbdac.player

import org.junit.Assert.*
import org.junit.Test

class ConstructionCleanupTest {
    @Test fun playerReleasePrecedesBindingAndAllOwnedCleanupIsAttempted() {
        val original = IllegalStateException("construction"); val order = mutableListOf<String>()
        cleanupFailedConstruction(original, listOf(
            { order += "player"; throw IllegalStateException("release") },
            { order += "binding"; throw IllegalStateException("binding") },
            { order += "scope" },
        ))
        assertEquals(listOf("player", "binding", "scope"), order)
        assertEquals(listOf("release", "binding"), original.suppressed.map { it.message })
    }
}
