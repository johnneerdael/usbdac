package dev.usbdac.player

import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.MediaSource
import dev.usbdac.media3.NativePcmOccurrence

/** Actual player presentation, with a timeline-validated outer period UID. */
@UnstableApi
data class NativePresentationWitness(val currentPeriodId: MediaSource.MediaPeriodId?, val currentWindowIndex: Int,
    val positionMs: Long, val reason: Int, val periodMappedToCurrentWindow: Boolean,
    val readingPeriodId: MediaSource.MediaPeriodId? = null, val readingWindowIndex: Int = -1, val readingPeriodMappedToWindow: Boolean = false,
    val playWhenReady: Boolean? = null, val isPlaying: Boolean? = null) {
    /** Local source and playlist UIDs live in different Media3 masking/concatenation domains. */
    fun matches(occurrence: NativePcmOccurrence): Boolean {
        return samePeriod(currentPeriodId, periodMappedToCurrentWindow, occurrence)
    }
    fun matchesReading(occurrence: NativePcmOccurrence): Boolean = samePeriod(readingPeriodId, readingPeriodMappedToWindow, occurrence)
    private fun samePeriod(value: MediaSource.MediaPeriodId?, mapped: Boolean, occurrence: NativePcmOccurrence): Boolean {
        val current = value ?: return false
        val local = occurrence.periodId
        return mapped && current.windowSequenceNumber >= 0 && current.windowSequenceNumber == local.windowSequenceNumber &&
            current.adGroupIndex == local.adGroupIndex && current.adIndexInAdGroup == local.adIndexInAdGroup && current.nextAdGroupIndex == local.nextAdGroupIndex
    }
}
