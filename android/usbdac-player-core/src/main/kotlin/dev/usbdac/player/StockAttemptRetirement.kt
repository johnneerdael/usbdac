package dev.usbdac.player

import java.util.IdentityHashMap

/** Exact stock source attempt; one instance is captured by its factory/loader closures. */
internal class StockAttemptRetirement(private val playbackLooper: android.os.Looper) {
    internal enum class State { OPEN, WAITING, RETIRED, UNRESOLVED }
    internal enum class Kind { WORKER, SOURCE }
    internal class Ticket internal constructor(internal val owner: StockAttemptRetirement, internal val kind: Kind,
        internal val knownLazy: Boolean = false, internal val onKnownUnused: (() -> Unit)? = null) { internal var finished = false; internal var opened = false }
    private val tickets = java.util.Collections.newSetFromMap(IdentityHashMap<Ticket, Boolean>())
    private var sealed = false
    private var failed = false
    private var sourceReleased = false
    private var playbackDrained = false
    private var drainPosted = false
    @Volatile private var flacObserver: ProtectedFlacIsoObserver? = null
    @Synchronized fun enableProtectedFlac(uri: android.net.Uri) { if (flacObserver == null && !sealed) flacObserver = ProtectedFlacIsoObserver(uri) }
    fun observeFlacOpening(owner: Any) { try { flacObserver?.opening(owner) } catch (_: Exception) { flacObserver?.invalidate() } }
    fun observeFlacOpenFailed() { flacObserver?.invalidate() }
    fun observeFlacOpen(owner: Any, uri: android.net.Uri, effective: android.net.Uri?, position: Long, requestedLength: Long, length: Long, headers: Map<String, List<String>>) {
        try { flacObserver?.opened(owner, uri, effective, position, requestedLength, length, headers) } catch (_: Exception) { flacObserver?.invalidate() }
    }
    fun observeFlacRead(owner: Any, data: ByteArray, offset: Int, count: Int) {
        try { flacObserver?.read(owner, data, offset, count) } catch (_: Exception) { flacObserver?.invalidate() }
    }
    fun observeFlacClose(owner: Any) { flacObserver?.closed(owner) }
    fun observeFlacEof(owner: Any) { flacObserver?.eof(owner) }
    fun protectedFlacTiming(): ProtectedFlacIsoObserver.Evidence? = flacObserver?.snapshot()
    private val mutableState = kotlinx.coroutines.flow.MutableStateFlow(State.OPEN)
    val snapshots: kotlinx.coroutines.flow.StateFlow<State> = mutableState
    fun restartFence(): RestartRetirementFence = RestartRetirementFence { state() == State.RETIRED }
    private fun publish() { mutableState.value = state() }

    @Synchronized fun register(kind: Kind = Kind.WORKER, knownLazy: Boolean = false, onKnownUnused: (() -> Unit)? = null): Ticket? {
        val lateSourceFromOwnedWorker = sealed && kind == Kind.SOURCE && tickets.any { it.kind == Kind.WORKER }
        if ((sealed && !lateSourceFromOwnedWorker) || tickets.size >= 4096) { failed = true; publish(); return null }
        return Ticket(this, kind, knownLazy, onKnownUnused).also(tickets::add).also { publish() }
    }
    @Synchronized fun opened(ticket: Ticket?) {
        if (ticket == null || ticket.owner !== this || ticket.finished || ticket.kind != Kind.SOURCE) { failed = true; publish(); return }
        ticket.opened = true
    }
    @Synchronized fun completed(ticket: Ticket) {
        if (ticket.owner !== this) { failed = true; publish(); return }
        if (ticket.finished) return
        if (!tickets.remove(ticket)) { failed = true; publish(); return }
        ticket.finished = true
        settleLazyAndDrain()
        publish()
    }
    @Synchronized fun unresolved(ticket: Ticket?) {
        if (ticket != null && ticket.owner !== this) return
        failed = true
        publish()
    }
    /** Call only after the real source and all period release calls have returned. */
    @Synchronized fun sourceReleased() { sourceReleased = true; sealed = true; settleLazyAndDrain(); publish() }
    private fun settleLazyAndDrain() {
        if (!sealed || tickets.any { it.kind == Kind.WORKER }) return
        tickets.filter { it.kind == Kind.SOURCE && it.knownLazy && !it.opened }.forEach {
            it.finished = true; tickets.remove(it)
            try { it.onKnownUnused?.invoke() } catch (_: Exception) { failed = true }
        }
        if (tickets.isEmpty()) postPlaybackDrain()
    }
    /** Post only after all owned workers and DataSources finished; queued callbacks run first. */
    @Synchronized fun postPlaybackDrain(): Boolean {
        if (failed || !sourceReleased || tickets.isNotEmpty() || drainPosted) return false
        drainPosted = true
        if (!android.os.Handler(playbackLooper).post {
            synchronized(this) { if (!failed && sourceReleased && tickets.isEmpty()) playbackDrained = true else failed = true; publish() }
        }) { failed = true; publish(); return false }
        return true
    }
    @Synchronized fun state(): State = when {
        failed -> State.UNRESOLVED
        !sealed -> State.OPEN
        !sourceReleased || tickets.isNotEmpty() || !playbackDrained -> State.WAITING
        else -> State.RETIRED
    }
}
