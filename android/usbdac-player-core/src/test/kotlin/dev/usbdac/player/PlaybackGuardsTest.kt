package dev.usbdac.player

import org.junit.Assert.*
import org.junit.Test

class PlaybackGuardsTest {
    @Test fun permissionGrantMustBeCurrentActiveAndActuallyGranted() {
        val generation = PermissionGeneration()
        val token = generation.invalidate()
        assertTrue(generation.accepts(token, true, true) { true })
        assertFalse(generation.accepts(token, true, true) { false })
        assertFalse(generation.accepts(token, true, false) { error("must not inspect denied grant") })
        assertFalse(generation.accepts(token, false, true) { error("released handle") })
        generation.invalidate()
        assertFalse(generation.accepts(token, true, true) { error("stale request") })
        val newer = generation.invalidate()
        assertTrue(generation.accepts(newer, true, true) { true })
    }
    @Test fun lossBlocksFallbackUntilExplicitReselectionAndIgnoresOldEvents() {
        val loss = RouteLossLatch()
        val old = Any(); val current = Any()
        assertFalse(loss.markLost(current, old))
        assertFalse(loss.blocksOpen())
        assertTrue(loss.markLost(current, current))
        assertTrue(loss.blocksOpen())
        assertTrue(loss.isLossOf(current))
        assertFalse(loss.isLossOf(old))
        loss.reset()
        assertFalse(loss.blocksOpen())
        assertFalse(loss.isLossOf(current))
    }
}
