package dev.usbdac.formats.fluidsynth
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.TimeUnit
import java.util.concurrent.CountDownLatch
import android.os.SystemClock
import android.os.Debug
import android.app.ActivityManager
import android.content.Context
import android.util.Log
import kotlin.math.abs
@RunWith(AndroidJUnit4::class)
class FluidSynthOfflineRenderTest {
    private fun assertActualSchedule(expected: LongArray, trace: LongArray) {
        assertEquals(expected.size / 6 * 7, trace.size)
        for (i in 0 until expected.size / 6) {
            for (field in 0 until 6) assertEquals(expected[i * 6 + field], trace[i * 7 + field])
            assertEquals(expected[i * 6 + 4], trace[i * 7 + 6])
        }
    }
    @Test fun timelineRendersAndRetires() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val midi = instrumentation.context.assets.open("fluid-accepted/timeline.mid").use { it.readBytes() }
        val manager = instrumentation.targetContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val before = ActivityManager.MemoryInfo().also(manager::getMemoryInfo)
        val loadStart = SystemClock.elapsedRealtime()
        val session = FluidSynthSession(instrumentation.targetContext, midi)
        try {
            session.prepared.toCompletableFuture().get(95, TimeUnit.SECONDS)
            val loadMillis = SystemClock.elapsedRealtime() - loadStart
            val initialHandle = FluidSynthSession::class.java.getDeclaredField("handle").apply { isAccessible = true }.getLong(session)
            val owner = FluidSynthDebug.ownerStats(initialHandle)!!
            val process = Debug.MemoryInfo().also { Debug.getMemoryInfo(it) }
            val hwm = java.io.File("/proc/self/status").useLines { lines -> lines.firstOrNull { it.startsWith("VmHWM:") } ?: "unavailable" }
            Log.i("FluidSynthScoped", "total=${before.totalMem} available=${before.availMem} low=${before.lowMemory} loadMs=$loadMillis pssKb=${process.totalPss} peak=$hwm stagingPeak=${owner[0]} operations=${owner[1]} assetBytes=${owner[2]} activeHandles=${owner[3]} stagingLive=${owner[4]} nativeLoadNs=${owner[5]}")
            assertTrue(owner[0] > 0 && owner[0] <= 268435456L)
            assertEquals(0L, owner[4])
            assertTrue(owner[5] > 0 && owner[5] <= 30000000000L)
            val competitor = FluidSynthSession(instrumentation.targetContext, midi)
            try {
                try { competitor.prepared.toCompletableFuture().get(5, TimeUnit.SECONDS); throw AssertionError("Second resident bank was admitted") }
                catch (expected: java.util.concurrent.ExecutionException) { assertTrue(expected.cause is FluidSynthFailure.ResourceBusy) }
            } finally { assertEquals(FluidSynthCloseResult.RETIRED, competitor.close()) }
            val renderStart = SystemClock.elapsedRealtime()
            var frames = 0L
            var energy = 0.0
            var chunk = 0
            var testedZero = false
            while (true) {
                var block = session.pull().get(30, TimeUnit.SECONDS)
                var samples = block.copySamples()
                if (samples.isEmpty()) break
                assertEquals(0, samples.size % 2)
                assertTrue(samples.all { it.isFinite() && abs(it) <= 1f })
                if (!testedZero) {
                    try { session.pull().get(5, TimeUnit.SECONDS); throw AssertionError("Second outstanding block was accepted") }
                    catch (expected: java.util.concurrent.ExecutionException) { /* expected refusal */ }
                    assertTrue(block.isCurrent())
                    session.setPaused(true)
                    assertFalse(block.isCurrent())
                    session.setPaused(false)
                    assertTrue(block.isCurrent())
                    assertEquals(0L, session.acknowledge(block, 0).get(5, TimeUnit.SECONDS))
                    val reoffered = session.pull().get(5, TimeUnit.SECONDS)
                    val reofferedSamples = reoffered.copySamples()
                    assertTrue(samples.contentEquals(reofferedSamples))
                    block = reoffered
                    samples = reofferedSamples
                    testedZero = true
                }
                val n = minOf(samples.size / 2, intArrayOf(63, 257, 127)[chunk++ % 3])
                energy += samples.take(n * 2).sumOf { abs(it.toDouble()) }
                frames = session.acknowledge(block, n).get(5, TimeUnit.SECONDS)
            }
            val renderMillis = SystemClock.elapsedRealtime() - renderStart
            Log.i("FluidSynthScoped", "timelineRenderMs=$renderMillis frames=$frames")
            assertTrue(renderMillis <= 30000)
            assertEquals(132288L, frames)
            val timeline = session.timeline().get(5, TimeUnit.SECONDS)
            assertEquals(36250L, timeline.scoreEndFrame)
            assertEquals(36288L, timeline.effectiveLastEventFrame)
            assertEquals(132288L, timeline.renderedEndFrame)
            assertEquals(frames, timeline.emittedFrames)
            assertTrue(energy > 0)
            val traceHandle = FluidSynthSession::class.java.getDeclaredField("handle").apply { isAccessible = true }.getLong(session)
            assertActualSchedule(FluidSynthProbe.parse(midi)!!, FluidSynthDebug.eventTrace(traceHandle)!!)
            val callbackStarted = CountDownLatch(1)
            val releaseCallback = CountDownLatch(1)
            // This callback is after natural EOS; the token contains no pending PCM.
            val pending = session.pull().thenApplyAsync { block ->
                check(block.frames == 0)
                callbackStarted.countDown()
                check(releaseCallback.await(5, TimeUnit.SECONDS))
                block
            }
            assertTrue(callbackStarted.await(5, TimeUnit.SECONDS))
            val handleField = FluidSynthSession::class.java.getDeclaredField("handle").apply { isAccessible = true }
            FluidSynthDebug.delayRetirement(handleField.getLong(session), 1000)
            val cancelStart = SystemClock.elapsedRealtime()
            session.cancel()
            assertTrue(SystemClock.elapsedRealtime() - cancelStart < 500)
            assertEquals(FluidSynthCloseResult.UNRESOLVED, session.close(1))
            releaseCallback.countDown()
            val outstanding = pending.get(5, TimeUnit.SECONDS)
            assertFalse(outstanding.isCurrent())
            try { session.acknowledge(outstanding, 0).get(5, TimeUnit.SECONDS); throw AssertionError("Stale block accepted") }
            catch (expected: java.util.concurrent.ExecutionException) { /* expected refusal */ }
            val whileRetiring = FluidSynthSession(instrumentation.targetContext, midi)
            try {
                try { whileRetiring.prepared.toCompletableFuture().get(5, TimeUnit.SECONDS); throw AssertionError("Permit released before native retirement") }
                catch (expected: java.util.concurrent.ExecutionException) { assertTrue(expected.cause is FluidSynthFailure.ResourceBusy) }
            } finally { assertEquals(FluidSynthCloseResult.RETIRED, whileRetiring.close()) }
            assertEquals(FluidSynthCloseResult.RETIRED, session.close(5000))
            assertTrue(session.retirement!!.silenceVerified)
            assertTrue(session.retirement!!.discardedFrames in 64L..96000L)
            val fractional = instrumentation.context.assets.open("fluid-accepted/fractional.mid").use { it.readBytes() }
            val replay = FluidSynthSession(instrumentation.targetContext, fractional)
            try {
                replay.prepared.toCompletableFuture().get(95, TimeUnit.SECONDS)
                var fractionalFrames = 0L
                var fractionalEnergy = 0.0
                while (true) {
                    val block = replay.pull().get(30, TimeUnit.SECONDS)
                    if (block.frames == 0) break
                    val count = minOf(block.frames,113)
                    val samples = block.copySamples()
                    assertTrue(samples.all { it.isFinite() && abs(it) <= 1f })
                    fractionalEnergy += samples.take(count * 2).sumOf { abs(it.toDouble()) }
                    fractionalFrames = replay.acknowledge(block,count).get(5, TimeUnit.SECONDS)
                }
                assertEquals(96128L, fractionalFrames)
                assertTrue(fractionalEnergy > 0)
                val fractionalHandle = FluidSynthSession::class.java.getDeclaredField("handle").apply { isAccessible = true }.getLong(replay)
                assertActualSchedule(FluidSynthProbe.parse(fractional)!!, FluidSynthDebug.eventTrace(fractionalHandle)!!)
                val closeFromDelivery = replay.pull().thenApply { replay.close() }
                assertEquals(FluidSynthCloseResult.RETIRED, closeFromDelivery.get(10, TimeUnit.SECONDS))
            } finally { assertEquals(FluidSynthCloseResult.RETIRED, replay.close()) }
        } finally { assertEquals(FluidSynthCloseResult.RETIRED, session.close()) }
    }
}
