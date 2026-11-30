package dev.usbdac.player

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.C
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.exoplayer.source.WrappingMediaSource
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.Allocator
import java.util.IdentityHashMap

/** Wraps only the source actually created by the core-owned stock factory. */
@OptIn(UnstableApi::class)
internal interface StockAdaptiveCarrier { val sdkClearAdaptive: Boolean }
internal class StockAdmissionSource(child: MediaSource, private val issuer: SourceStreamAdmissionIssuer,
    private val attemptSupplier: () -> StockAttemptRetirement? = { null },
    private val pinnedProgressive: PinnedProgressiveExtractorReceipt? = null,
    override val sdkClearAdaptive: Boolean = false) : WrappingMediaSource(child), StockAdaptiveCarrier {
    private var owner: SourceStreamAdmissionIssuer.Source? = null
    private val periods = java.util.Collections.newSetFromMap(IdentityHashMap<Period, Boolean>())
    private val retiringOwners = java.util.Collections.newSetFromMap(IdentityHashMap<SourceStreamAdmissionIssuer.Source, Boolean>())
    private fun retireOwnerIfReady(value: SourceStreamAdmissionIssuer.Source?) {
        if (value != null && value in retiringOwners && periods.none { it.sourceOwner === value } && issuer.retire(value)) retiringOwners.remove(value)
    }
    override fun prepareSourceInternal() {
        owner = issuer.source(this)
        super.prepareSourceInternal()
    }
    override fun createPeriod(id: MediaSource.MediaPeriodId, allocator: Allocator, startPositionUs: Long): MediaPeriod =
        Period(super.createPeriod(id, allocator, startPositionUs), owner, attemptSupplier()).also(periods::add)
    override fun releasePeriod(mediaPeriod: MediaPeriod) {
        val period = mediaPeriod as Period
        period.revoke()
        super.releasePeriod(period.child)
        period.retire()
        periods.remove(period)
        retireOwnerIfReady(period.sourceOwner)
    }
    override fun releaseSourceInternal() {
        val ending = owner; owner = null
        if (ending != null) retiringOwners.add(ending)
        ending?.let(issuer::revoke)
        periods.toList().filter { it.sourceOwner === ending }.forEach { it.revoke() }
        super.releaseSourceInternal(); retireOwnerIfReady(ending)
    }
    private inner class Period(val child: MediaPeriod, val sourceOwner: SourceStreamAdmissionIssuer.Source?, val attempt: StockAttemptRetirement?) : MediaPeriod by child, StockPeriodReceiptCarrier {
        private var lease: SourceStreamAdmissionIssuer.Period? = null
        private val streams = IdentityHashMap<SampleStream, SourceStreamAdmissionIssuer.Stream>()
        override fun stockPeriodReceipt(): StockPeriodReceipt? = lease?.let { StockPeriodReceipt(issuer, it, pinnedProgressive) }
        override fun prepare(callback: MediaPeriod.Callback, positionUs: Long) {
            child.prepare(object : MediaPeriod.Callback {
                override fun onPrepared(mediaPeriod: MediaPeriod) {
                    lease = sourceOwner?.let { issuer.period(it, this@Period, SourceStreamAdmissionIssuer.Contract.STOCK_METADATA_PEEK, attempt) }
                    callback.onPrepared(this@Period)
                }
                override fun onContinueLoadingRequested(source: MediaPeriod) = callback.onContinueLoadingRequested(this@Period)
            }, positionUs)
        }
        override fun selectTracks(selections: Array<out ExoTrackSelection?>, mayRetainStreamFlags: BooleanArray,
            result: Array<SampleStream?>, streamResetFlags: BooleanArray, positionUs: Long): Long {
            val position = child.selectTracks(selections, mayRetainStreamFlags, result, streamResetFlags, positionUs)
            val current = java.util.Collections.newSetFromMap(IdentityHashMap<SampleStream, Boolean>())
            result.forEachIndexed { index, stream -> if (stream != null) {
                current.add(stream)
                if (streamResetFlags[index]) streams.remove(stream)?.let(issuer::retire)
                if (!streams.containsKey(stream)) lease?.let { issuer.stream(it, stream) }?.let { streams[stream] = it }
            } }
            streams.keys.toList().filter { it !in current }.forEach { streams.remove(it)?.let(issuer::retire) }
            return position
        }
        override fun seekToUs(positionUs: Long): Long {
            val old = streams.keys.toList(); streams.values.toList().forEach(issuer::retire); streams.clear()
            val result = child.seekToUs(positionUs)
            old.forEach { stream -> lease?.let { issuer.stream(it, stream) }?.let { streams[stream] = it } }
            return result
        }
        override fun readDiscontinuity(): Long {
            val result = child.readDiscontinuity()
            if (result != C.TIME_UNSET) {
                val current = streams.keys.toList(); streams.values.toList().forEach(issuer::retire); streams.clear()
                current.forEach { stream -> lease?.let { issuer.stream(it, stream) }?.let { streams[stream] = it } }
            }
            return result
        }
        fun revoke() { streams.values.toList().forEach(issuer::retire); streams.clear() }
        fun retire() { lease?.let(issuer::retire); lease = null }
    }
}
