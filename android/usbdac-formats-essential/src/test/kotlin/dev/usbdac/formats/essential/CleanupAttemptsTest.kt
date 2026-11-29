package dev.usbdac.formats.essential

import org.junit.Assert.*
import org.junit.Test

class CleanupAttemptsTest {
    @Test fun everyOwnedStepRunsAndFirstFailureSurvivesReportingFailure() {
        val first = IllegalStateException("child")
        val second = IllegalArgumentException("loader")
        val reported = mutableListOf<Throwable>()
        val visited = mutableListOf<String>()
        val cleanup = CleanupAttempts { error -> reported += error; if (error === first) throw UnsupportedOperationException("report") }
        cleanup.run { visited += "child"; throw first }
        cleanup.run { visited += "replay" }
        cleanup.run { visited += "loader"; throw second }
        cleanup.run { visited += "timeline" }
        try { cleanup.throwIfFailed(); fail("failure must propagate") } catch (error: IllegalStateException) {
            assertSame(first, error)
            assertTrue(error.suppressed.contains(second))
            assertEquals("report", error.suppressed.first().message)
        }
        assertEquals(listOf("child", "replay", "loader", "timeline"), visited)
        assertEquals(listOf(first, second), reported)
    }
}
