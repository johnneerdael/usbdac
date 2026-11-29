package dev.usbdac.player

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.MediaSource
import dev.usbdac.media3.NativePcmOccurrence
import org.junit.Assert.*
import org.junit.Test

@OptIn(UnstableApi::class)
class NativePresentationWitnessTest {
    @Test fun localAndPlaylistUidsNeedValidatedTimelineAndSameSequence() {
        val local = MediaSource.MediaPeriodId("child-local", 7)
        val occurrence = NativePcmOccurrence("run", "source", "queue", local, "audio:0", 0, 0)
        val outer = MediaSource.MediaPeriodId("playlist-uid", 7)
        assertTrue(NativePresentationWitness(outer, 1, 0, 0, true).matches(occurrence))
        assertFalse(NativePresentationWitness(outer, 1, 0, 0, false).matches(occurrence))
        assertFalse(NativePresentationWitness(MediaSource.MediaPeriodId("playlist-uid", 8), 1, 0, 0, true).matches(occurrence))
        assertFalse(NativePresentationWitness(null, 1, 0, 0, true).matches(occurrence))
    }
}
