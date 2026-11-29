package dev.usbdac.player

import androidx.annotation.RestrictTo
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SampleStream
import java.util.IdentityHashMap

/** Per-player authority for exact committed source, period and stream objects. */
@UnstableApi
internal class SourceStreamAdmissionIssuer {
    enum class Contract { OWNED_NATIVE, STOCK_METADATA_PEEK }
    class Source internal constructor(internal val issuer: SourceStreamAdmissionIssuer, internal val source: MediaSource, internal val generation: Long) {
        internal var retired = false
        internal var readRevoked = false
    }
    class Period internal constructor(internal val source: Source, internal val period: MediaPeriod, internal val generation: Long, internal val contract: Contract,
        internal val stockAttempt: StockAttemptRetirement?) {
        internal var retired = false
    }
    class Stream internal constructor(internal val period: Period, internal val stream: SampleStream, internal val generation: Long) {
        internal var retired = false
    }
    private var nextGeneration = 1L
    private val sources = IdentityHashMap<MediaSource, MutableSet<Source>>()
    private var sourceCount = 0
    private val periods = IdentityHashMap<MediaPeriod, Period>()
    private val streams = IdentityHashMap<SampleStream, Stream>()
    private fun generation(): Long { check(nextGeneration < Long.MAX_VALUE); return nextGeneration++ }

    /** Invoke only for a library-owned, actually created routed source. */
    @Synchronized fun source(source: MediaSource): Source? {
        if (sourceCount >= 256) return null
        return Source(this, source, generation()).also { sources.getOrPut(source) { mutableSetOf() }.add(it); sourceCount++ }
    }

    /** Invoke only after the named library-owned child period has actually committed. */
    @Synchronized fun period(source: Source, period: MediaPeriod, contract: Contract, stockAttempt: StockAttemptRetirement? = null): Period? {
        if (source.issuer !== this || source.retired || source.readRevoked || sources[source.source]?.contains(source) != true || periods.containsKey(period) || periods.size >= 512) return null
        return Period(source, period, generation(), contract, stockAttempt).also { periods[period] = it }
    }

    /** Bind the exact stream returned by that committed period's selectTracks. */
    @Synchronized fun stream(period: Period, stream: SampleStream): Stream? {
        if (!valid(period)) return null
        val old = streams[stream]
        if (old != null) return old.takeIf { !it.retired && it.period === period }
        if (streams.size >= 1024) return null
        return Stream(period, stream, generation()).also { streams[stream] = it }
    }

    /** Capture once for this consumer generation; never refresh on behalf of an old reader. */
    @Synchronized fun capture(stream: SampleStream): Stream? {
        val lease = streams[stream] ?: return null
        return lease.takeIf { !it.retired && valid(it.period) }
    }
    /** A capability never waives format/session/encrypted-sample checks. */
    @Synchronized fun contract(stream: SampleStream, lease: Stream): Contract? =
        lease.period.contract.takeIf { lease.stream === stream && streams[stream] === lease && !lease.retired && valid(lease.period) }
    @Synchronized fun stockAttempt(stream: SampleStream, lease: Stream): StockAttemptRetirement? =
        lease.period.stockAttempt.takeIf { lease.stream === stream && streams[stream] === lease && !lease.retired && valid(lease.period) }
    @Synchronized fun matches(period: Period, actual: MediaPeriod): Boolean = period.period === actual && valid(period)
    private fun valid(period: Period): Boolean = !period.retired && periods[period.period] === period &&
        !period.source.retired && !period.source.readRevoked && period.source.issuer === this && sources[period.source.source]?.contains(period.source) == true

    @Synchronized fun revoke(source: Source) {
        if (source.issuer === this && sources[source.source]?.contains(source) == true) source.readRevoked = true
    }

    @Synchronized fun retire(stream: Stream): Boolean {
        if (streams[stream.stream] !== stream || stream.retired) return false
        stream.retired = true; streams.remove(stream.stream); return true
    }
    @Synchronized fun retire(period: Period): Boolean {
        if (periods[period.period] !== period || period.retired) return false
        streams.values.filter { it.period === period }.forEach { it.retired = true; streams.remove(it.stream) }
        period.retired = true; periods.remove(period.period); return true
    }
    @Synchronized fun retire(source: Source): Boolean {
        val generations = sources[source.source] ?: return false
        if (source.issuer !== this || !generations.contains(source) || source.retired || periods.values.any { it.source === source }) return false
        source.retired = true; generations.remove(source); sourceCount--; if (generations.isEmpty()) sources.remove(source.source); return true
    }
}
