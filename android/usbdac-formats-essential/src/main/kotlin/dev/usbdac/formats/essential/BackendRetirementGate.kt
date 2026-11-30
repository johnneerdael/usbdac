package dev.usbdac.formats.essential

import dev.usbdac.media3.NativePcmOccurrence

/** Serialized period/worker handoff; closing acknowledgment is independent of root release. */
internal class BackendRetirementGate(private val lock: Any, private val wake: () -> Unit) {
    private enum class State { ACTIVE, REQUESTED, CLOSING, RETIRED, REPREPARING, HANDED_OFF }
    private var state = State.ACTIVE
    private var requested: NativePcmOccurrence? = null
    private var acknowledged: NativePcmOccurrence? = null

    fun request(expected: NativePcmOccurrence, current: NativePcmOccurrence?): Boolean = synchronized(lock) {
        if (acknowledged == expected && state in setOf(State.RETIRED, State.REPREPARING, State.HANDED_OFF)) return true
        if (expected != current) return false
        if ((state == State.REQUESTED || state == State.CLOSING) && requested == expected) return true
        if (state != State.ACTIVE) return false
        requested = expected; state = State.REQUESTED; wake(); true
    }
    fun cancel(expected: NativePcmOccurrence): Boolean = synchronized(lock) {
        if (state != State.REQUESTED || requested != expected) return false
        requested = null; state = State.ACTIVE; wake(); true
    }
    fun begin(): NativePcmOccurrence? = synchronized(lock) {
        if (state != State.REQUESTED) return null
        state = State.CLOSING; requested
    }
    fun acknowledge(expected: NativePcmOccurrence) = synchronized(lock) {
        check(state == State.CLOSING && requested == expected)
        acknowledged = expected; requested = null; state = State.RETIRED; wake()
    }
    fun acknowledgeFinalClose(expected: NativePcmOccurrence) = synchronized(lock) {
        if (state == State.ACTIVE || (state in setOf(State.REQUESTED, State.CLOSING) && requested == expected)) {
            acknowledged = expected; requested = null; state = State.RETIRED; wake()
        }
    }
    fun acknowledged(expected: NativePcmOccurrence): Boolean = synchronized(lock) { acknowledged == expected }
    fun pending(expected: NativePcmOccurrence): Boolean = synchronized(lock) {
        ((state == State.REQUESTED || state == State.CLOSING) && requested == expected) ||
            (state == State.REPREPARING && acknowledged == expected)
    }
    fun hasRequest(): Boolean = synchronized(lock) { state == State.REQUESTED }
    fun claim(expected: NativePcmOccurrence): dev.usbdac.media3.NativeBackendHandoff = synchronized(lock) {
        when {
            acknowledged == expected && state == State.RETIRED -> { state = State.HANDED_OFF; wake(); dev.usbdac.media3.NativeBackendHandoff.CLAIMED }
            acknowledged == expected && state == State.HANDED_OFF -> dev.usbdac.media3.NativeBackendHandoff.CLAIMED
            acknowledged == expected && (state == State.REPREPARING || state == State.ACTIVE) -> dev.usbdac.media3.NativeBackendHandoff.RESELECTED
            requested == expected && state in setOf(State.REQUESTED, State.CLOSING) -> dev.usbdac.media3.NativeBackendHandoff.WAITING
            else -> dev.usbdac.media3.NativeBackendHandoff.STALE
        }
    }
    fun beginReprepare(): Boolean = synchronized(lock) {
        if (state != State.RETIRED) return false
        state = State.REPREPARING; wake(); true
    }
    fun authorizeReselection(expected: NativePcmOccurrence, current: NativePcmOccurrence?): Boolean = synchronized(lock) {
        val old = acknowledged ?: return state == State.ACTIVE && current == expected
        if (current != expected || expected.occurrenceToken != old.occurrenceToken || expected.queueOccurrenceToken != old.queueOccurrenceToken ||
            expected.periodId != old.periodId || expected.trackId != old.trackId || expected.descriptorRevision != old.descriptorRevision || expected.seekGeneration <= old.seekGeneration) return false
        when (state) {
            State.RETIRED, State.HANDED_OFF -> { state = State.REPREPARING; wake(); true }
            State.REPREPARING, State.ACTIVE -> true
            else -> false
        }
    }
    fun needsReprepare(): Boolean = synchronized(lock) { state == State.REPREPARING }
    fun waitingAfterHandoff(): Boolean = synchronized(lock) { state == State.HANDED_OFF }
    fun isRetired(): Boolean = synchronized(lock) { state == State.RETIRED }
    fun activated() = synchronized(lock) { check(state == State.REPREPARING); state = State.ACTIVE; wake() }
}
