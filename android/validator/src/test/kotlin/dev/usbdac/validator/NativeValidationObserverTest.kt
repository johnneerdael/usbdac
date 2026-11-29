package dev.usbdac.validator

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.MediaSource
import dev.usbdac.media3.NativePcmBlockKey
import dev.usbdac.media3.NativePcmDescriptor
import dev.usbdac.media3.NativePcmObservationChannel
import dev.usbdac.media3.NativePcmOccurrence
import java.io.File
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

@OptIn(UnstableApi::class)
class NativeValidationObserverTest {
    private fun reference(bytes: ByteArray) = ReferenceCorpus.Case("native", 2, 1, File("unused"), "media", ReferenceCorpus.sha256(bytes),
        sourceValidBits = 32, codec = "FLAC", container = "FLAC", expectedPcm = bytes, seekMs = 0, pauseApplicable = false)
    private fun base(token: String = "source") = NativePcmOccurrence("run", token, "queue-$token", MediaSource.MediaPeriodId("period-$token", 1), null, 0, 0)
    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(2)
        while (!condition() && System.nanoTime() < deadline) Thread.yield()
        assertTrue(condition())
    }
    @Test fun correctlyHashedWrongReferenceFailsActualComparison() {
        val actual = byteArrayOf(1,0,0,0, 2,0,0,0)
        val incorrectReference = actual.copyOf().also { it[0] = 3 }
        val expected = reference(incorrectReference)
        assertEquals(ReferenceCorpus.sha256(incorrectReference), expected.referenceSha256)
        val channel = NativePcmObservationChannel("run"); val source = base(); channel.registerOccurrence(source)
        val track = source.copy(trackId = "native-stream:0")
        val observer = NativeValidationObserver(expected, channel)
        try {
            assertTrue(channel.offerSource(source, "preparing", "test"))
            assertTrue(channel.offerDescriptor(track, NativePcmDescriptor("FLAC", "FLAC", 32, 32, 48000, 2, 1, 0, 0, "SOURCE")))
            val key = NativePcmBlockKey(track, 0, 0, 1, 32, 48000, 2, 0, 1, 48000)
            assertTrue(channel.reserveRetirement(key)); assertNotNull(channel.offerNormalized(key, ByteBuffer.wrap(actual)))
            val reservation = channel.reserveAccepted(key, 0, 1, 8, ByteBuffer.wrap(actual))!!
            channel.commit(reservation, 1); channel.retire(key, 1, 1, "consumed"); assertTrue(channel.offerEos(track, 1))
            await { observer.summary().singleOrNull()?.eos == true }
            assertTrue(observer.summary().single().error!!.contains("mismatch"))
        } finally { channel.offerSource(source, "source_retired", "closed"); await { observer.sourceRetirementsComplete() }; observer.stop() }
    }
    @Test fun failedCaseCanRetireWithoutContaminatingNextCase() {
        fun run(fail: Boolean): NativeValidationObserver {
            val channel = NativePcmObservationChannel("run"); val source = base(if (fail) "bad" else "good")
            channel.registerOccurrence(source)
            val observer = NativeValidationObserver(reference(ByteArray(8)), channel)
            assertTrue(channel.offerSource(source, "preparing", "test"))
            if (fail) assertTrue(channel.offerSource(source, "native_failed", "decoder rejected"))
            assertTrue(channel.offerSource(source, "source_retired", "closed"))
            await { observer.sourceRetirementsComplete() }
            return observer
        }
        val failed = run(true)
        assertNotNull(failed.failure()); assertTrue(failed.sourceRetirementsComplete()); failed.stop()
        val next = run(false)
        assertNull(next.failure()); assertTrue(next.sourceRetirementsComplete()); next.stop()
    }
    @Test fun pausedReadAheadUsesSourceIdentityBeforeSecondDescriptor() {
        val channel = NativePcmObservationChannel("run")
        val first = base("first").copy(periodId = MediaSource.MediaPeriodId("local-first", 10))
        val second = base("second").copy(periodId = MediaSource.MediaPeriodId("local-second", 11))
        channel.registerOccurrence(first); channel.registerOccurrence(second)
        val observer = NativeValidationObserver(reference(ByteArray(8)), channel)
        try {
            channel.offerSource(first, "preparing", "test"); channel.offerSource(second, "preparing", "test")
            val witness = dev.usbdac.player.NativePresentationWitness(MediaSource.MediaPeriodId("outer-first", 10), 0, 0, -3, true,
                MediaSource.MediaPeriodId("outer-second", 11), 1, true, false, false)
            observer.witness("playlist", witness)
            await { observer.hasReadAheadWitness() }
            assertTrue(observer.readAheadMatches(first.copy(trackId = "native-stream:0"), second.copy(trackId = "native-stream:0")))
            assertFalse(observer.readAheadMatches(second.copy(trackId = "native-stream:0"), first.copy(trackId = "native-stream:0")))
        } finally {
            channel.offerSource(first, "source_retired", "closed"); channel.offerSource(second, "source_retired", "closed")
            await { observer.sourceRetirementsComplete() }; observer.stop()
        }
    }
    @Test fun staleDescriptorRevisionCannotAuthorizeAnotherEpoch() {
        val channel = NativePcmObservationChannel("run"); val source = base(); channel.registerOccurrence(source)
        val first = source.copy(trackId = "native-stream:0")
        val later = first.copy(descriptorRevision = 1, seekGeneration = 1)
        val observer = NativeValidationObserver(reference(ByteArray(8)), channel)
        try {
            channel.offerSource(source, "preparing", "test")
            channel.offerDescriptor(first, NativePcmDescriptor("FLAC", "FLAC", 32, 32, 48000, 2, 1, 0, 0, "SOURCE"))
            val key = NativePcmBlockKey(later, 0, 0, 1, 32, 48000, 2, 0, 1, 48000)
            assertTrue(channel.reserveRetirement(key)); assertNotNull(channel.offerNormalized(key, ByteBuffer.wrap(ByteArray(8))))
            channel.retire(key, 0, 0, "seek")
            await { observer.summary().singleOrNull() != null }
            assertTrue(observer.summary().single().error!!.contains("descriptor"))
        } finally { channel.offerSource(source, "source_retired", "closed"); await { observer.sourceRetirementsComplete() }; observer.stop() }
    }
    @Test fun unmappedReadAheadDoesNotBlockCurrentOccurrenceAcknowledgement() {
        val channel = NativePcmObservationChannel("run")
        val current = base("current").copy(periodId = MediaSource.MediaPeriodId("local-current", 10))
        val future = base("future").copy(periodId = MediaSource.MediaPeriodId("local-future", 11))
        channel.registerOccurrence(current); channel.registerOccurrence(future)
        val nowRef = reference(ByteArray(8)); val nextBytes = byteArrayOf(1, 0, 0, 0, 2, 0, 0, 0)
        val nextRef = reference(nextBytes)
        val observer = NativeValidationObserver(nowRef, channel, mapOf(0 to nowRef, 1 to nextRef), stockWindowIndex = 2)
        val currentTrack = current.copy(trackId = "native-stream:0"); val futureTrack = future.copy(trackId = "native-stream:0")
        val descriptor = NativePcmDescriptor("FLAC", "FLAC", 32, 32, 48000, 2, 1, 0, 0, "SOURCE")
        fun offer(track: NativePcmOccurrence, pcm: ByteArray) {
            val key = NativePcmBlockKey(track, 0, 0, 1, 32, 48000, 2, 0, 1, 48000)
            assertTrue(channel.reserveRetirement(key)); assertNotNull(channel.offerNormalized(key, ByteBuffer.wrap(pcm)))
            channel.commit(channel.reserveAccepted(key, 0, 1, 8, ByteBuffer.wrap(pcm))!!, 1)
            channel.retire(key, 1, 1, "consumed"); channel.offerEos(track, 1)
        }
        try {
            channel.offerSource(current, "preparing", "test"); channel.offerSource(future, "preparing", "test")
            // Deliberately put the unresolved future descriptor before current PCM.
            channel.offerDescriptor(futureTrack, descriptor); offer(futureTrack, nextBytes)
            channel.offerDescriptor(currentTrack, descriptor)
            observer.witness("mixed", dev.usbdac.player.NativePresentationWitness(MediaSource.MediaPeriodId("outer-current", 10), 0, 0, 0, true))
            offer(currentTrack, ByteArray(8))
            await { observer.summary().any { it.occurrence == currentTrack && it.eos } }
            assertTrue(observer.exactEpoch(observer.summary().single { it.occurrence == currentTrack }, 0, nowRef))
            assertFalse(channel.isDrained()) // Future leases wait only on their own mapping.
            observer.witness("mixed", dev.usbdac.player.NativePresentationWitness(MediaSource.MediaPeriodId("outer-future", 11), 1, 0, 0, true))
            await { observer.summary().any { it.occurrence == futureTrack && it.eos } }
            assertTrue(observer.exactEpoch(observer.summary().single { it.occurrence == futureTrack }, 0, nextRef))
            // IDs describe actual publication order, independent of deferred processing order.
            assertTrue(observer.summary().single { it.occurrence == futureTrack }.firstAcceptedOrder!! <
                observer.summary().single { it.occurrence == currentTrack }.firstAcceptedOrder!!)
        } finally {
            channel.offerSource(current, "source_retired", "closed"); channel.offerSource(future, "source_retired", "closed")
            await { observer.sourceRetirementsComplete() }; observer.stop()
        }
    }

    @Test fun wavPackFloatUsesExactRawWordsAndRequiresVerifiedGroup() {
        val bytes = ByteArray(512 * 2 * 4).also { it[3] = 0x80.toByte(); it[4] = 1 }
        val expected = ReferenceCorpus.Case("wv-f32", 2, 512, File("unused"), "media", ReferenceCorpus.sha256(bytes),
            codec = "WavPack", container = "WAVPACK", expectedPcm = bytes, numericKind = ReferenceCorpus.NumericKind.IEEE_FLOAT32,
            sourceValidBits = 32, fidelity = "pure_lossless", channelOrderEvidence = "wavpack_channel_identities")
        val channel = NativePcmObservationChannel("run"); val source = base(); channel.registerOccurrence(source)
        val track = source.copy(trackId = "native-stream:0"); val observer = NativeValidationObserver(expected, channel)
        try {
            channel.offerSource(source, "preparing", "test")
            channel.offerDescriptor(track, NativePcmDescriptor("WavPack", "WAVPACK", 32, 32, 48000, 2, 512, 0, 0, "SOURCE",
                "wavpack_channel_identities", dev.usbdac.media3.NativePcmNumericKind.IEEE_FLOAT32, 127, false,
                "libwavpack-5.9.0-pcm", 10, "pure_lossless", listOf(1, 2)))
            val key = NativePcmBlockKey(track, 0, 0, 512, 32, 48000, 2, 0, 1, 48000,
                dev.usbdac.media3.NativePcmNumericKind.IEEE_FLOAT32, 0, 512, dev.usbdac.media3.NativePcmSpanKind.VERIFIED_CODING_GROUP)
            assertTrue(channel.reserveRetirement(key)); assertNotNull(channel.offerNormalized(key, ByteBuffer.wrap(bytes)))
            channel.commit(channel.reserveAccepted(key, 0, 512, 8, ByteBuffer.wrap(bytes))!!, 512)
            channel.retire(key, 512, 512, "consumed"); channel.offerEos(track, 512)
            await { observer.summary().singleOrNull()?.eos == true }
            assertTrue(observer.exactEpoch(observer.summary().single(), 0)); assertNull(observer.failure())
            assertEquals(listOf(0L to 512), observer.summary().single().verifiedGroups)
        } finally { channel.offerSource(source, "source_retired", "closed"); await { observer.sourceRetirementsComplete() }; observer.stop() }
    }

}
