@file:Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")

package dev.usbdac.formats.archive

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.*
import org.junit.Test
import androidx.media3.exoplayer.source.MediaSource
import dev.usbdac.media3.NativePcmOccurrence
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.util.Clock
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.RendererConfiguration
import androidx.media3.exoplayer.BaseRenderer
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.SinglePeriodTimeline
import dev.usbdac.BitPerfectState
import dev.usbdac.PcmOutput
import dev.usbdac.StreamRequest
import dev.usbdac.WriteFormat
import dev.usbdac.media3.*
import dev.usbdac.formats.essential.*
import dev.usbdac.player.*
import java.nio.ByteBuffer
import kotlinx.coroutines.flow.MutableStateFlow

class OrderedPreparationGateTest {
    @OptIn(UnstableApi::class)
    @Test fun realGateAdmittedRendererAndSinkKeepPlayingIntervalDistinctFromReadAhead() {
        val gate = OrderedPreparationGate(); val timeline = SinglePeriodTimeline(85333, true, false, false, null, MediaItem.EMPTY)
        val uid = timeline.getUidOfPeriod(0)
        fun occurrence(token: String, sequence: Long) = NativePcmOccurrence("run", token, "same-source", MediaSource.MediaPeriodId("local", sequence), "audio", 0, 0)
        val a = occurrence("a", 8); val b = occurrence("b", 9); val c = occurrence("c", 10)
        val ticketA = gate.register(a.copy(trackId = null)); val ticketB = gate.register(b.copy(trackId = null)); val ticketC = gate.register(c.copy(trackId = null))
        assertTrue(ticketA.await { false }); assertTrue(ticketA.beginOpen()); ticketA.opened()
        assertTrue(ticketB.await { false }); assertTrue(ticketB.beginOpen()); ticketB.opened()
        val waiting = Thread { ticketC.await { false } }.apply { isDaemon = true }; waiting.start()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (gate.preparationSnapshot()?.waiting == null && System.nanoTime() < deadline) Thread.yield()
        assertNotNull(gate.preparationSnapshot()?.waiting)
        var written = 0L; var played = 0L; var opens = 0; var closes = 0
        val accepted = java.io.ByteArrayOutputStream()
        val target = object : OutputSource {
            override fun open(request: StreamRequest): OpenedOutput {
                opens++
                val pcm = object : PcmOutput {
                    override val writableBytes get() = ((4800L - (written - played)).coerceAtLeast(0) * 8).toInt()
                    override fun write(buffer: ByteBuffer): Int {
                        val n = minOf(buffer.remaining(), writableBytes) / 8 * 8
                        val bytes = ByteArray(n); buffer.get(bytes); accepted.write(bytes); written += n / 8; return n
                    }
                    override fun play() = Unit; override fun pause() = Unit; override fun flush() = Unit; override fun drain() = Unit
                    override val isDrained get() = played == written
                    override val playedFrames get() = played; override val latencyFrames get() = written - played
                    override val bitPerfect = MutableStateFlow<BitPerfectState>(BitPerfectState.Unverifiable("test"))
                    override fun close() { closes++ }
                }
                return OpenedOutput(pcm, WriteFormat(request.sampleRate, request.channels, 4, 32, request.sampleRate, request.encoding), request)
            }
            override fun close(output: OpenedOutput) = output.output.close()
            override fun takeLookAgain() = false
            override fun setVolumeMultiplier(multiplier: Float) = Unit
        }
        val descriptor = NativeBackendDescriptor("test", "WavPack", "audio/wavpack", 48000, 2, 32, 4096,
            NativePcmNumericKind.SIGNED_MSB_INT32, null, false, "pure_lossless", "layout", 0, listOf(1, 2))
        val oldGate = BackendRetirementGate(Any()) {}; val nextGate = BackendRetirementGate(Any()) {}
        val old = NormalizedPcmSampleStream(descriptor, a, oldGate); val next = NormalizedPcmSampleStream(descriptor, b, nextGate)
        assertTrue(old.offer(0, NativeNormalizedBlock(0, 0, 4096, descriptor.numericKind, ByteArray(32768) { 1 }, 2, 0, 4096))); old.end(0)
        assertTrue(next.offer(0, NativeNormalizedBlock(0, 0, 4096, descriptor.numericKind, ByteArray(32768) { 2 }, 2, 0, 4096))); next.end(0)
        val lease = SinkLease(); val rawSink = UsbDacAudioSink(target); val sink = LeaseAudioSink(PolicyAudioSink(rawSink, false, null) {}, lease)
        val renderer = NativeAudioRenderer(sink, { _, _, _ -> }, null, { true })
        val stockSink = LeaseAudioSink(UsbDacAudioSink(target), lease); val tracker = NativeTerminalPositionTracker(); val startup = NativeDrainStartGate()
        val stock = object : BaseRenderer(C.TRACK_TYPE_AUDIO) {
            override fun getName() = "unused-stock"
            override fun supportsFormat(format: Format) = RendererCapabilities.create(C.FORMAT_UNSUPPORTED_TYPE)
            override fun render(positionUs: Long, elapsedRealtimeUs: Long) = Unit
            override fun isReady() = false
            override fun isEnded() = false
        }
        val router = AudioRendererRouter(stock, renderer, stockSink, sink, lease, { true }, tracker, startup, gate) { renderer.isDecoderRetired() }
        val outerA = MediaSource.MediaPeriodId(uid, 8); val outerB = MediaSource.MediaPeriodId(uid, 9)
        router.init(0, PlayerId.UNSET, Clock.DEFAULT)
        router.enable(RendererConfiguration.DEFAULT, arrayOf(old.trackFormat()), AdmittedSampleStream(old), 0, false, false, 0, 0, outerA)
        repeat(40) { router.render(0, 0) }
        assertEquals(4096L, written); assertEquals(0L, played); assertTrue(router.hasReadStreamToEnd()); assertTrue(router.isReady)
        router.replaceStream(arrayOf(next.trackFormat()), AdmittedSampleStream(next), 85333, 85333, outerB)
        var iterations = 0
        while (iterations++ < 40) {
            router.render(0, 0)
            val retired = oldGate.begin()
            if (retired != null) oldGate.acknowledge(retired)
        }
        assertEquals(4800L, written); assertEquals(0L, played); assertEquals(1, opens)
        assertEquals(4096L, rawSink.acceptedNativeInterval(a)!!.outputEnd)
        val baseline = DefaultLoadControl(); val control = NativeDrainStartLoadControl(baseline, startup); control.onPrepared(PlayerId.UNSET)
        val parameters = LoadControl.Parameters(PlayerId.UNSET, timeline, outerA, 0, 170666, 1f, false, false, C.TIME_UNSET, C.TIME_UNSET)
        assertTrue(baseline.shouldContinueLoading(parameters)); assertFalse(baseline.shouldStartPlayback(parameters)); assertTrue(control.shouldStartPlayback(parameters))
        assertEquals(0L, router.positionUs)
        repeat(3) { router.render(0, 0) }; assertEquals(0L, router.positionUs)
        router.start(); played = 4096
        iterations = 0
        while (iterations++ < 40) {
            router.render(85333, 0)
            val retired = oldGate.begin()
            if (retired != null) oldGate.acknowledge(retired)
        }
        assertEquals(8192L, written); assertEquals(4096L, played)
        assertEquals(85333L, router.positionUs)
        assertArrayEquals(ByteArray(32768) { 1 } + ByteArray(32768) { 2 }, accepted.toByteArray())
        router.stop(); assertFalse(control.shouldStartPlayback(parameters)) // only successor audio remains
        router.start(); played = 8192; assertEquals(170666L, router.positionUs); router.stop()
        ticketA.retired(); waiting.join(2000); assertFalse(waiting.isAlive)
        ticketC.cancel(); ticketB.retired(); router.disable(); router.reset(); control.onReleased(PlayerId.UNSET)
        assertEquals(1, closes)
    }
    @Test fun saturationSnapshotUsesOpenedTicketsAndOnlyProvenQueueMapping() {
        val gate = OrderedPreparationGate()
        fun owner(queue: String, token: String, sequence: Long) = NativePcmOccurrence("run", token, queue, MediaSource.MediaPeriodId("local", sequence), null, 0, 0)
        val first = owner("queue", "first", 8); val second = owner("queue", "second", 9); val waiting = owner("queue", "waiting", 10)
        val a = gate.register(first); val b = gate.register(second); val c = gate.register(waiting)
        assertTrue(a.await { false }); assertTrue(b.await { false }); assertTrue(a.beginOpen()); assertTrue(b.beginOpen())
        gate.bindPreparationOwner(first.copy(trackId = "audio"), MediaSource.MediaPeriodId("outer", 8))
        val opening = gate.preparationSnapshot()!!; assertTrue(opening.opened.isEmpty())
        a.opened(); b.opened()
        fun awaitCapacity(claim: dev.usbdac.formats.essential.NativePreparationClaim, token: String): Thread {
            val worker = Thread { claim.await { false } }.apply { isDaemon = true }; worker.start()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (gate.preparationSnapshot()?.waiting?.occurrence?.occurrenceToken != token && System.nanoTime() < deadline) Thread.yield()
            assertEquals(token, gate.preparationSnapshot()?.waiting?.occurrence?.occurrenceToken)
            return worker
        }
        val cThread = awaitCapacity(c, "waiting")
        val full = gate.preparationSnapshot()!!
        assertNotEquals(opening.revision, full.revision); assertEquals(2, full.opened.size)
        assertEquals(MediaSource.MediaPeriodId("outer", 10), full.waiting!!.outerPeriodId)
        assertEquals(setOf(8L, 9L), full.opened.map { it.outerPeriodId!!.windowSequenceNumber }.toSet())
        val other = owner("other-queue", "other", 11); val d = gate.register(other)
        c.cancel(); cThread.join(2000); assertFalse(cThread.isAlive)
        val dThread = awaitCapacity(d, "other")
        assertNull(gate.preparationSnapshot()!!.waiting!!.outerPeriodId)
        d.cancel(); dThread.join(2000); assertFalse(dThread.isAlive); a.retired(); b.retired()
    }
    @Test fun conflictingAndRetiredBindingsCannotMapAnotherOwner() {
        val gate = OrderedPreparationGate()
        val old = NativePcmOccurrence("run", "old", "q", MediaSource.MediaPeriodId("local", 1), null, 0, 0)
        val ticket = gate.register(old); assertTrue(ticket.await { false }); assertTrue(ticket.beginOpen()); ticket.opened()
        gate.bindPreparationOwner(old.copy(trackId = "audio"), MediaSource.MediaPeriodId("outer-a", 1))
        gate.bindPreparationOwner(old.copy(trackId = "audio"), MediaSource.MediaPeriodId("outer-b", 1))
        assertNull(gate.preparationSnapshot()!!.opened.single().outerPeriodId)
        val revision = gate.preparationSnapshot()!!.revision
        ticket.retired(); assertNotEquals(revision, gate.preparationSnapshot()!!.revision)
        val next = old.copy(occurrenceToken = "new", periodId = MediaSource.MediaPeriodId("local", 2))
        val replacement = gate.register(next); assertTrue(replacement.await { false }); assertTrue(replacement.beginOpen()); replacement.opened()
        gate.bindPreparationOwner(old.copy(trackId = "audio"), MediaSource.MediaPeriodId("outer-a", 1))
        assertNull(gate.preparationSnapshot()!!.opened.single().outerPeriodId)
        replacement.retired()
    }
    @Test fun releasedSpeculationCannotOvertakeNewlySelectedSuccessor() {
        val gate = OrderedPreparationGate()
        val current = gate.register(); val removed = gate.register(); val selected = gate.register(); val later = gate.register()
        assertTrue(current.await { false }); assertTrue(current.beginOpen())
        assertTrue(removed.await { false }); removed.cancel()
        assertTrue(selected.await { false }); assertTrue(selected.beginOpen())
        val entered = CountDownLatch(1); val acquired = AtomicBoolean(false)
        val worker = Thread { entered.countDown(); acquired.set(later.await { false }) }
        worker.start(); assertTrue(entered.await(1, TimeUnit.SECONDS)); assertFalse(acquired.get())
        current.retired(); worker.join(1000)
        assertFalse(worker.isAlive); assertTrue(acquired.get())
        selected.retired(); later.retired()
    }
    @Test fun failedPeriodConstructionReleasesItsUnopenedTicketExactlyOnce() {
        val gate=OrderedPreparationGate(); val failed=gate.register()
        assertTrue(failed.await { false }); failed.cancel(); failed.retired()
        val first=gate.register(); val second=gate.register()
        assertTrue(first.await { false }); assertTrue(second.await { false })
        assertTrue(first.beginOpen()); assertTrue(second.beginOpen()); first.retired(); second.retired()
    }
    @Test fun synchronousRegistrationKeepsCurrentAndSuccessorAheadOfSpeculation() {
        val gate=OrderedPreparationGate(); val current=gate.register(); val successor=gate.register(); val later=gate.register()
        assertTrue(current.await { false }); assertTrue(successor.await { false }); assertTrue(current.beginOpen()); assertTrue(successor.beginOpen())
        val entered=CountDownLatch(1); val got=AtomicBoolean(false)
        val worker=Thread { entered.countDown(); got.set(later.await { false }) }; worker.start(); assertTrue(entered.await(1,TimeUnit.SECONDS))
        assertFalse(got.get()); current.retired(); worker.join(1000); assertFalse(worker.isAlive); assertTrue(got.get())
        assertTrue(later.beginOpen()); successor.retired(); later.retired()
    }
    @Test fun cancellationBeforeOpenFreesOnceButAnOpeningOwnerKeepsItsClaim() {
        val gate=OrderedPreparationGate(); val current=gate.register(); val removedSuccessor=gate.register(); val replacement=gate.register()
        assertTrue(current.await { false }); assertTrue(current.beginOpen()); assertTrue(removedSuccessor.await { false })
        removedSuccessor.cancel(); removedSuccessor.cancel(); assertFalse(removedSuccessor.beginOpen())
        assertTrue(replacement.await { false }); assertTrue(replacement.beginOpen())
        val next=gate.register(); current.cancel() // an opened/possibly opening resource still owns its permit
        val entered=CountDownLatch(1); val acquired=AtomicBoolean(false); val worker=Thread { entered.countDown(); acquired.set(next.await { false }) }; worker.start()
        assertTrue(entered.await(1,TimeUnit.SECONDS)); assertFalse(acquired.get()); current.retired(); worker.join(1000); assertFalse(worker.isAlive); assertTrue(acquired.get())
        replacement.retired(); next.retired()
    }
    @Test fun closingCancelsGrantedAndQueuedPreopenClaims() {
        val gate=OrderedPreparationGate(); val first=gate.register(); val second=gate.register(); val third=gate.register()
        assertTrue(first.await { false }); assertTrue(first.beginOpen()); assertTrue(second.await { false })
        gate.stopWaiting(); assertFalse(second.beginOpen()); assertFalse(third.await { false }); first.retired()
    }
}
