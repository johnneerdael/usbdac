package dev.usbdac.player

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import dev.usbdac.media3.NativePcmOccurrence
import dev.usbdac.media3.PcmFrameDomain
import dev.usbdac.media3.PlayerPcmOriginPermit
import dev.usbdac.media3.PlayerPcmOriginOffer
import dev.usbdac.media3.PlayerPcmOriginRetirement

/** One immutable source AU and its decoder/output obligations. */
@OptIn(UnstableApi::class)
class Eac3OwnedOrigin private constructor(private val binding: Eac3SourceBinding?) {
    private val lock = Any()
    private var references = 1 // Decoder enumeration stays open until seal().
    private var sealed = false
    private var cancelled = false
    private var released = false

    class Obligation internal constructor(private val owner: Eac3OwnedOrigin,
        val start: Long, val frames: Long, val epoch: Long) : PlayerPcmOriginPermit {
        private val end = Math.addExact(start, frames)
        private var occurrence: NativePcmOccurrence? = null
        private var offered: PlayerPcmOriginOffer? = null
        private var retired = false
        private val ranges = ArrayList<Pair<Long, Long>>()
        fun bind(actual: NativePcmOccurrence): Boolean = synchronized(owner.lock) {
            if (retired || owner.cancelled || actual.seekGeneration != epoch || (occurrence != null && occurrence != actual)) false
            else { occurrence = actual; true }
        }
        fun markOffered(offer: PlayerPcmOriginOffer): Boolean = synchronized(owner.lock) {
            if (retired || owner.cancelled || occurrence == null || offered != null || offer.permit !== this || offer.occurrence != occurrence) false
            else { offered = offer; true }
        }
        override fun mayDeliver(): Boolean = synchronized(owner.lock) { !retired && !owner.cancelled && !owner.released }
        override fun retired(result: PlayerPcmOriginRetirement) = synchronized(owner.lock) {
            if (retired || offered == null || result.offer !== offered || result.occurrence != occurrence || result.sourceRange.domain != PcmFrameDomain.SOURCE ||
                result.sourceRange.epoch != epoch || result.sourceRange.start < start || result.sourceRange.endExclusive > end ||
                result.sourceRange.frames <= 0) return@synchronized
            val next = result.sourceRange.start to result.sourceRange.endExclusive
            if (ranges.any { next.first < it.second && it.first < next.second }) return@synchronized
            ranges.add(next)
            ranges.sortBy { it.first }
            var index = 0
            while (index + 1 < ranges.size) {
                if (ranges[index].second == ranges[index + 1].first) {
                    ranges[index] = ranges[index].first to ranges[index + 1].second
                    ranges.removeAt(index + 1)
                } else index++
            }
            if (ranges.sumOf { it.second - it.first } == frames) { retired = true; owner.releaseReference() }
        }
        /** Only a queue-owned block that was never offered may be dropped here. */
        fun cancelUntransferred() = synchronized(owner.lock) {
            if (!retired && offered == null) { retired = true; owner.releaseReference() }
        }
    }
    fun isActive(): Boolean = synchronized(lock) { !cancelled && !released }
    fun obligation(start: Long, frames: Long, epoch: Long): Obligation = synchronized(lock) {
        require(start >= 0 && frames > 0 && epoch >= 0)
        check(!sealed && !cancelled && !released && references < Int.MAX_VALUE)
        references++
        Obligation(this, start, frames, epoch)
    }
    fun seal() = synchronized(lock) {
        if (!sealed) { sealed = true; releaseReference() }
    }
    fun cancel() = synchronized(lock) {
        cancelled = true
        if (!sealed) { sealed = true; releaseReference() }
    }
    private fun releaseReference() {
        check(references > 0)
        references--
        if (references == 0 && !released) { released = true; binding?.releaseOutput() }
    }
    companion object {
        /** Called only on the playback owner after actual source proof is consumed. */
        fun capture(proof: Eac3EncodedAccessUnitProof): Eac3OwnedOrigin? {
            if (!proof.isCurrent() || proof.sourceBinding?.retainForOutput() == false) return null
            if (!proof.isCurrent()) { proof.sourceBinding?.releaseOutput(); return null }
            return Eac3OwnedOrigin(proof.sourceBinding)
        }
    }
}
