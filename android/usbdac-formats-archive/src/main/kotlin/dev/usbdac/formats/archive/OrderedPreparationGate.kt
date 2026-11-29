package dev.usbdac.formats.archive

import dev.usbdac.formats.essential.NativePreparationClaim
import java.util.ArrayDeque

/** Registration occurs synchronously in the configured Player's createPeriod order. */
internal class OrderedPreparationGate(private val capacity: Int = 2) : dev.usbdac.media3.NativePreparationEvidenceSource {
    init { require(capacity == 2) }
    private enum class State { WAITING, GRANTED, OPENING, OPENED, RELEASED }
    private val lock = Object(); private val pending = ArrayDeque<Ticket>(); private val tickets = mutableSetOf<Ticket>(); private var held = 0; private var stopping = false
    private val scope = Any(); private var revision = 0L; private var nextOrder = 0L
    private data class SourceKey(val queue: String, val localUid: Any)
    private val outerUids = mutableMapOf<SourceKey, Any>()
    private val conflicting = mutableSetOf<SourceKey>()
    private fun changed() { check(revision < Long.MAX_VALUE); revision++ }
    fun register(owner: dev.usbdac.media3.NativePcmOccurrence? = null): NativePreparationClaim = synchronized(lock) {
        check(!stopping) { "Preparation gate is retiring" }
        check(nextOrder < Long.MAX_VALUE) { "Preparation order exhausted" }
        Ticket(owner, ++nextOrder).also { tickets.add(it); pending.addLast(it); changed(); promote() }
    }
    fun stopWaiting() = synchronized(lock) {
        stopping = true; changed()
        tickets.toList().forEach { it.cancelLocked() }; lock.notifyAll()
    }
    private fun promote() {
        while (!stopping && held < capacity && pending.isNotEmpty()) {
            val next = pending.removeFirst(); if (next.state != State.WAITING) continue
            next.state = State.GRANTED; held++; changed()
        }
        lock.notifyAll()
    }
    override fun bindPreparationOwner(occurrence: dev.usbdac.media3.NativePcmOccurrence, outerPeriodId: androidx.media3.exoplayer.source.MediaSource.MediaPeriodId) = synchronized(lock) {
        val owner = tickets.mapNotNull { it.owner }.singleOrNull { it.occurrenceToken == occurrence.occurrenceToken && it.queueOccurrenceToken == occurrence.queueOccurrenceToken && it.periodId == occurrence.periodId } ?: return@synchronized
        val local = owner.periodId
        if (local.windowSequenceNumber != outerPeriodId.windowSequenceNumber || local.adGroupIndex != outerPeriodId.adGroupIndex ||
            local.adIndexInAdGroup != outerPeriodId.adIndexInAdGroup || local.nextAdGroupIndex != outerPeriodId.nextAdGroupIndex) return@synchronized
        val key = SourceKey(owner.queueOccurrenceToken, local.periodUid)
        val previous = outerUids[key]
        if (previous == null && key !in conflicting) { outerUids[key] = outerPeriodId.periodUid; changed() }
        else if (previous != null && previous != outerPeriodId.periodUid) { outerUids.remove(key); conflicting.add(key); changed() }
    }
    override fun preparationSnapshot(): dev.usbdac.media3.NativePreparationSnapshot? = synchronized(lock) {
        if (stopping) return@synchronized null
        fun owner(ticket: Ticket): dev.usbdac.media3.NativePreparationOwner? {
            val occurrence = ticket.owner ?: return null
            val local = occurrence.periodId
            val uid = outerUids[SourceKey(occurrence.queueOccurrenceToken, local.periodUid)]
            val outer = uid?.let { if (local.isAd) androidx.media3.exoplayer.source.MediaSource.MediaPeriodId(it, local.adGroupIndex, local.adIndexInAdGroup, local.windowSequenceNumber)
                else androidx.media3.exoplayer.source.MediaSource.MediaPeriodId(it, local.windowSequenceNumber, local.nextAdGroupIndex) }
            return dev.usbdac.media3.NativePreparationOwner(occurrence, outer, ticket.order)
        }
        val opening = tickets.filter { it.state == State.OPENED }.sortedBy { it.order }.map { owner(it) ?: return@synchronized null }
        val waiting = pending.firstOrNull { it.state == State.WAITING }?.takeIf { it.waitingOnCapacity }?.let { owner(it) ?: return@synchronized null }
        dev.usbdac.media3.NativePreparationSnapshot(scope, revision, capacity, java.util.Collections.unmodifiableList(opening), waiting)
    }
    private fun pruneMappings() {
        val keys = tickets.mapNotNull { it.owner }.map { SourceKey(it.queueOccurrenceToken, it.periodId.periodUid) }.toSet()
        outerUids.keys.retainAll(keys); conflicting.retainAll(keys)
    }
    private inner class Ticket(val owner: dev.usbdac.media3.NativePcmOccurrence?, val order: Long) : NativePreparationClaim {
        var state = State.WAITING
        var waitingOnCapacity = false
        override fun await(cancelled: () -> Boolean): Boolean {
            var interrupted = false
            try {
                synchronized(lock) {
                    while (state == State.WAITING && !stopping && !cancelled()) {
                        if (!waitingOnCapacity) { waitingOnCapacity = true; changed() }
                        lock.wait(25)
                    }
                    if (waitingOnCapacity) { waitingOnCapacity = false; changed() }
                    if (cancelled() || stopping) cancelLocked()
                    return state == State.GRANTED
                }
            } catch (_: InterruptedException) {
                interrupted = true; synchronized(lock) { if (waitingOnCapacity) { waitingOnCapacity = false; changed() }; cancelLocked() }; return false
            } finally { if (interrupted) Thread.currentThread().interrupt() }
        }
        override fun beginOpen(): Boolean = synchronized(lock) {
            if (state != State.GRANTED || stopping) { cancelLocked(); return false }
            state = State.OPENING; changed(); true
        }
        override fun opened() = synchronized(lock) { check(state == State.OPENING); state = State.OPENED; changed() }
        override fun cancel() = synchronized(lock) { cancelLocked() }
        fun cancelLocked() {
            when (state) {
                State.WAITING -> { pending.remove(this); state = State.RELEASED; changed() }
                State.GRANTED -> { state = State.RELEASED; held--; changed() }
                State.OPENING, State.OPENED, State.RELEASED -> Unit
            }
            if (state == State.RELEASED) { tickets.remove(this); pruneMappings() }
            promote()
        }
        override fun retired() = synchronized(lock) {
            when (state) {
                State.WAITING -> { pending.remove(this); state = State.RELEASED; changed() }
                State.GRANTED, State.OPENING, State.OPENED -> { state = State.RELEASED; held--; changed() }
                State.RELEASED -> Unit
            }
            if (state == State.RELEASED) { tickets.remove(this); pruneMappings() }
            promote()
        }
    }
}
