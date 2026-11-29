package dev.usbdac.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SampleStream
import dev.usbdac.media3.NativeBackendRetirementStream
import dev.usbdac.media3.NativePcmOccurrence
import org.junit.Assert.*
import org.junit.Test

@OptIn(UnstableApi::class)
class AdmittedBackendRetirementTest {
    @Test fun routineFormatResetsDoNotAccumulateStaleRetirementKeys() {
        val base = NativePcmOccurrence("run", "occ", "queue", MediaSource.MediaPeriodId("period", 4), "audio:0", 0, 0)
        val child = object : SampleStream, NativeBackendRetirementStream {
            var epoch = 0L
            override fun nativeOccurrence() = base.copy(seekGeneration = epoch)
            override fun markBackendOccurrenceAdmitted(expected: NativePcmOccurrence) = expected == nativeOccurrence()
            override fun requestBackendRetirement(expected: NativePcmOccurrence) = expected == nativeOccurrence()
            override fun backendRetired(expected: NativePcmOccurrence) = false
            override fun backendRetirementPending(expected: NativePcmOccurrence) = false
            override fun claimBackendHandoff(expected: NativePcmOccurrence) = dev.usbdac.media3.NativeBackendHandoff.STALE
            override fun authorizeBackendReselection(expected: NativePcmOccurrence) = expected == nativeOccurrence()
            override fun activateBackend(expected: NativePcmOccurrence) = expected == nativeOccurrence()
            override fun cancelPendingBackendRetirement(expected: NativePcmOccurrence) = expected == nativeOccurrence()
            override fun isReady() = true
            override fun maybeThrowError() = Unit
            override fun skipData(positionUs: Long) = 0
            override fun readData(holder: FormatHolder, buffer: DecoderInputBuffer, readFlags: Int): Int {
                holder.format = Format.Builder().setSampleMimeType("audio/raw").build(); return C.RESULT_FORMAT_READ
            }
        }
        val stream = AdmittedSampleStream(child); val holder = FormatHolder(); val buffer = DecoderInputBuffer(0)
        repeat(300) { epoch ->
            child.epoch = epoch.toLong()
            assertEquals(C.RESULT_FORMAT_READ, stream.readData(holder, buffer, 0))
            if (epoch == 0) assertTrue(stream.requestBackendRetirement(base))
            if (epoch > 0) assertFalse(stream.requestBackendRetirement(base.copy(seekGeneration = epoch.toLong() - 1)))
        }
        assertTrue(stream.requestBackendRetirement(base.copy(seekGeneration = 299)))
    }
    @Test fun retirementForwardingRequiresClearAdmissionAndKeepsTheExactOccurrence() {
        val key = NativePcmOccurrence("run", "occ", "queue", MediaSource.MediaPeriodId("period", 4), "audio:0", 2, 0)
        val child = object : SampleStream, NativeBackendRetirementStream {
            var encrypted = false; var calls = 0
            override fun nativeOccurrence() = key
            override fun markBackendOccurrenceAdmitted(expected: NativePcmOccurrence) = expected == key
            override fun requestBackendRetirement(expected: NativePcmOccurrence): Boolean { calls++; return expected == key }
            override fun backendRetired(expected: NativePcmOccurrence) = expected == key
            override fun backendRetirementPending(expected: NativePcmOccurrence) = false
            override fun claimBackendHandoff(expected: NativePcmOccurrence) = if (expected == key) dev.usbdac.media3.NativeBackendHandoff.CLAIMED else dev.usbdac.media3.NativeBackendHandoff.STALE
            override fun authorizeBackendReselection(expected: NativePcmOccurrence) = expected == key
            override fun activateBackend(expected: NativePcmOccurrence) = expected == key
            override fun cancelPendingBackendRetirement(expected: NativePcmOccurrence) = expected == key
            override fun isReady() = true
            override fun maybeThrowError() = Unit
            override fun skipData(positionUs: Long) = 0
            override fun readData(holder: FormatHolder, buffer: DecoderInputBuffer, readFlags: Int): Int {
                if (!encrypted) { holder.format = Format.Builder().setSampleMimeType("audio/raw").build(); return C.RESULT_FORMAT_READ }
                buffer.setFlags(C.BUFFER_FLAG_ENCRYPTED); return C.RESULT_BUFFER_READ
            }
        }
        val admitted = AdmittedSampleStream(child); assertFalse(admitted.requestBackendRetirement(key)); assertEquals(0, child.calls)
        val buffer = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL)
        assertEquals(C.RESULT_FORMAT_READ, admitted.readData(FormatHolder(), buffer, 0))
        assertTrue(admitted.requestBackendRetirement(key)); assertFalse(admitted.backendRetired(key.copy(seekGeneration = 3)))
        child.encrypted = true
        assertEquals(C.RESULT_NOTHING_READ, admitted.readData(FormatHolder(), buffer, SampleStream.FLAG_PEEK or SampleStream.FLAG_OMIT_SAMPLE_DATA))
        assertTrue(admitted.backendRetired(key)); assertFalse(admitted.backendRetired(key.copy(seekGeneration = 3)))
        assertFalse(admitted.cancelPendingBackendRetirement(key)); assertEquals(1, child.calls)
    }
    @Test fun peekOrOmittedFormatCannotActivateBackend() {
        val key = NativePcmOccurrence("run", "occ", "queue", MediaSource.MediaPeriodId("period", 4), "audio:0", 0, 0)
        val child = object : SampleStream, NativeBackendRetirementStream, dev.usbdac.media3.NativeTerminalPositionStream {
            var activations = 0
            override fun nativeTerminalPosition() = dev.usbdac.media3.NativeTerminalPosition(key, null, null, false)
            override fun nativeOccurrence() = key
            override fun markBackendOccurrenceAdmitted(expected: NativePcmOccurrence) = expected == key
            override fun requestBackendRetirement(expected: NativePcmOccurrence) = false
            override fun backendRetired(expected: NativePcmOccurrence) = false
            override fun backendRetirementPending(expected: NativePcmOccurrence) = false
            override fun claimBackendHandoff(expected: NativePcmOccurrence) = dev.usbdac.media3.NativeBackendHandoff.STALE
            override fun authorizeBackendReselection(expected: NativePcmOccurrence) = true
            override fun activateBackend(expected: NativePcmOccurrence): Boolean { activations++; return true }
            override fun cancelPendingBackendRetirement(expected: NativePcmOccurrence) = false
            override fun isReady() = true; override fun maybeThrowError() = Unit; override fun skipData(positionUs: Long) = 0
            override fun readData(holder: FormatHolder, buffer: DecoderInputBuffer, readFlags: Int): Int {
                holder.format = Format.Builder().setSampleMimeType("audio/raw").build(); return C.RESULT_FORMAT_READ
            }
        }
        val stream = AdmittedSampleStream(child); val buffer = DecoderInputBuffer(0)
        stream.readData(FormatHolder(), buffer, SampleStream.FLAG_PEEK); assertFalse(stream.activateBackend(key)); assertNull(stream.nativeTerminalPosition())
        stream.readData(FormatHolder(), buffer, SampleStream.FLAG_OMIT_SAMPLE_DATA); assertFalse(stream.activateBackend(key)); assertNull(stream.nativeTerminalPosition())
        stream.readData(FormatHolder(), buffer, 0); assertTrue(stream.activateBackend(key)); assertEquals(1, child.activations); assertNotNull(stream.nativeTerminalPosition())
    }
}
