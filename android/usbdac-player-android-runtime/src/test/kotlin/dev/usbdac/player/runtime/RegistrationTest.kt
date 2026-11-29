package dev.usbdac.player.runtime

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RegistrationTest {
    @Test fun concurrentSameImageHasOneWinnerAndDifferentImageCannotReplaceIt() {
        val executor = Executors.newFixedThreadPool(2)
        val start = CountDownLatch(1)
        try {
            val attempts = List(2) { executor.submit<Long> { start.await(); RustPlaybackRuntime.claimRegistration(42, 1, 0) } }
            start.countDown()
            val results = attempts.map { it.get() }
            val winner = results.single { it > 0 }
            assertEquals(1, results.count { it == 0L })
            assertTrue(RustPlaybackRuntime.claimRegistration(43, 1, 0) < 0)
            RustPlaybackRuntime.commitRegistration(winner)
            assertEquals(-winner, RustPlaybackRuntime.claimRegistration(42, 1, 0))
            assertTrue(RustPlaybackRuntime.claimRegistration(43, 1, 0) < 0)
        } finally { executor.shutdownNow() }
    }
}
