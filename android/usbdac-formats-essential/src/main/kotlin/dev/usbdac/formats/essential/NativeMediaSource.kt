package dev.usbdac.formats.essential

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.source.BaseMediaSource
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SinglePeriodTimeline
import androidx.media3.exoplayer.upstream.Allocator

/** Child source; the outer router owns occurrence identity and the host I/O lease. */
@OptIn(UnstableApi::class)
internal class NativeMediaSource(private val item: MediaItem, private val input: NativeHostIo, private val candidate: NativeCandidate?, private val occurrence: dev.usbdac.media3.NativePcmOccurrence?, private val observation: dev.usbdac.media3.NativePcmObservationChannel?, private val prepared: PreparedNativeLease<NativeInput>? = null,
    private val backend: PreparedNativeLease<PreparedNativeAudioInput>? = null,
    private val retirementRegistry: dev.usbdac.player.PlaybackRetirementRegistry? = null, private val onLoaderRetired: (Boolean) -> Unit) : BaseMediaSource() {
    private var durationUs = C.TIME_UNSET
    private fun publishTimeline() {
        refreshSourceInfo(SinglePeriodTimeline(durationUs, input.isSeekable(), false, false, null, item))
    }
    private var period: NativeMediaPeriod? = null
    override fun getMediaItem(): MediaItem = item
    override fun prepareSourceInternal(mediaTransferListener: TransferListener?) {
        publishTimeline()
    }
    override fun maybeThrowSourceInfoRefreshError() = Unit
    override fun createPeriod(id: MediaSource.MediaPeriodId, allocator: Allocator, startPositionUs: Long): MediaPeriod {
        check(period == null) { "Native source permits one live period" }
        return NativeMediaPeriod(input, candidate, occurrence, observation, prepared, backend, retirementRegistry) { value ->
            durationUs = value; publishTimeline()
        }.also { period = it }
    }
    override fun releasePeriod(mediaPeriod: MediaPeriod) {
        check(mediaPeriod === period)
        period?.release(onLoaderRetired); period = null
    }
    override fun releaseSourceInternal() { check(period == null) { "Release period before source" } }
}
