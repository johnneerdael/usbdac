package dev.usbdac.player

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** These states describe actual resource ownership, not elapsed time or release requests. */
enum class PlaybackParticipantState { NOT_APPLICABLE, ACTIVE, RELEASE_REQUESTED, QUIESCENT, FAILED, UNKNOWN }
enum class PlaybackRetirementOutcome { SUCCEEDED, FAILED, UNRESOLVED }

data class PlaybackParticipantSnapshot(val instanceId: Long, val generation: Long, val kind: String,
    val state: PlaybackParticipantState, val reason: String?, val failureObserved: Boolean, val loopPending: Boolean)
data class PlaybackRetirementSummary(val kind: String, val quiescentCount: Long, val notApplicableCount: Long, val failedCount: Long, val orderedDigest: String)
data class PlaybackParticipantIdentity(val instanceId: Long, val generation: Long, val kind: String)
data class PlaybackRetirementManifest(val identities: List<PlaybackParticipantIdentity>, val completed: List<PlaybackRetirementSummary>)
data class PlaybackRetirementSnapshot(val generation: Long, val admissionSealed: Boolean,
    val participants: List<PlaybackParticipantSnapshot>, val completed: List<PlaybackRetirementSummary>, val outcome: PlaybackRetirementOutcome,
    val cleanupReady: Boolean, val manifest: PlaybackRetirementManifest?)

/** Per-playback participant ownership. Only code holding its issued ticket can report its result. */
class PlaybackRetirementRegistry internal constructor(val generation: Long) {
    private val requiredKinds = setOf("PLAYER_RELEASE", "COMMAND_CALLBACKS", "STOCK_SOURCE", "RENDERER_SINK", "AUDIO_OUTPUT", "PLAYBACK_LOOP", "EXTENSION_BINDING")
    private data class Summary(var quiescent: Long = 0, var notApplicable: Long = 0, var failed: Long = 0, var digest: ByteArray = ByteArray(32))
    private val summaries = linkedMapOf<String, Summary>()
    private data class Record(val id: Long, val generation: Long, val kind: String,
        var state: PlaybackParticipantState, var reason: String?, var failureObserved: Boolean = false, var loopPending: Boolean = false)
    private val records = linkedMapOf<Long, Record>()
    private var next = 0L
    private var admissionSealed = false
    private var manifest: PlaybackRetirementManifest? = null
    private val mutable = MutableStateFlow(PlaybackRetirementSnapshot(generation, false, emptyList(), emptyList(), PlaybackRetirementOutcome.UNRESOLVED, false, null))
    val snapshots: StateFlow<PlaybackRetirementSnapshot> = mutable.asStateFlow()
    init { require(generation > 0) }
    companion object {
        private val LOOP_DEPENDENT = setOf("PLAYER_RELEASE", "RENDERER_SINK", "AUDIO_RENDERER", "AUDIO_SINK",
            "AUDIO_PROVIDER", "AUDIO_PROVIDER_INSTALL", "AUDIO_PROVIDER_CONSTRUCTION", "AUDIO_TRACK", "PROTECTED_PCM_SESSION_REF")
    }
    @Synchronized fun register(kind: String, instanceGeneration: Long = 0): PlaybackRetirementTicket {
        check(!admissionSealed && next < Long.MAX_VALUE) { "retirement participant admission closed" }
        require(kind.matches(Regex("[A-Z0-9_]{1,64}")) && instanceGeneration >= 0)
        if (records.size >= 64) compactCompleted()
        check(records.size < 64) { "too many unresolved retirement participants" }
        val id = ++next
        records[id] = Record(id, instanceGeneration, kind, PlaybackParticipantState.ACTIVE, null, loopPending = kind in LOOP_DEPENDENT)
        publish()
        return PlaybackRetirementTicket(this, id, instanceGeneration)
    }
    @Synchronized internal fun fixed(kind: String, state: PlaybackParticipantState, reason: String? = null): PlaybackRetirementTicket {
        require(state == PlaybackParticipantState.UNKNOWN || state == PlaybackParticipantState.NOT_APPLICABLE)
        val ticket = register(kind)
        update(ticket, state, reason)
        return ticket
    }
    @Synchronized fun seal() {
        if (!admissionSealed) {
            admissionSealed = true
            val identities = records.values.map { PlaybackParticipantIdentity(it.id, it.generation, it.kind) }
            val completed = summarySnapshots()
            manifest = PlaybackRetirementManifest(java.util.Collections.unmodifiableList(identities), java.util.Collections.unmodifiableList(completed))
            publish()
        }
    }
    @Synchronized internal fun update(ticket: PlaybackRetirementTicket, state: PlaybackParticipantState, reason: String?) {
        val record = records[ticket.id] ?: return
        if (record.generation != ticket.generation || record.state == PlaybackParticipantState.QUIESCENT || record.state == PlaybackParticipantState.NOT_APPLICABLE) return
        val allowed = when (state) {
            PlaybackParticipantState.RELEASE_REQUESTED -> record.state == PlaybackParticipantState.ACTIVE
            PlaybackParticipantState.QUIESCENT -> record.state in setOf(PlaybackParticipantState.RELEASE_REQUESTED, PlaybackParticipantState.UNKNOWN, PlaybackParticipantState.FAILED)
            PlaybackParticipantState.FAILED, PlaybackParticipantState.UNKNOWN -> true
            PlaybackParticipantState.NOT_APPLICABLE -> record.state in setOf(PlaybackParticipantState.ACTIVE, PlaybackParticipantState.RELEASE_REQUESTED)
            PlaybackParticipantState.ACTIVE -> false
        }
        if (!allowed) return
        if (state == PlaybackParticipantState.FAILED) record.failureObserved = true
        if (state in setOf(PlaybackParticipantState.QUIESCENT, PlaybackParticipantState.NOT_APPLICABLE, PlaybackParticipantState.FAILED)) record.loopPending = false
        record.state = state
        if (reason != null) record.reason = reason.take(256)
        publish()
    }
    @Synchronized internal fun loopWorkDone(ticket: PlaybackRetirementTicket) {
        val record = records[ticket.id] ?: return
        if (record.generation == ticket.generation && record.loopPending) { record.loopPending = false; publish() }
    }
    @Synchronized internal fun note(ticket: PlaybackRetirementTicket, reason: String) {
        val record = records[ticket.id] ?: return
        if (record.generation == ticket.generation) { record.reason = reason.take(256); publish() }
    }
    private fun compactCompleted() {
        val iterator = records.values.iterator()
        while (iterator.hasNext()) {
            val item = iterator.next()
            if (item.state != PlaybackParticipantState.QUIESCENT && item.state != PlaybackParticipantState.NOT_APPLICABLE) continue
            val summary = summaries[item.kind] ?: run {
                check(summaries.size < 64) { "retirement participant kind limit" }
                Summary().also { summaries[item.kind] = it }
            }
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            digest.update(summary.digest)
            digest.update(java.nio.ByteBuffer.allocate(16).putLong(item.id).putLong(item.generation).array())
            digest.update(item.kind.toByteArray(Charsets.UTF_8)); digest.update(item.state.ordinal.toByte()); digest.update(if (item.failureObserved) 1.toByte() else 0.toByte())
            summary.digest = digest.digest()
            if (item.failureObserved) summary.failed = Math.addExact(summary.failed, 1)
            if (item.state == PlaybackParticipantState.QUIESCENT) summary.quiescent = Math.addExact(summary.quiescent, 1)
            else summary.notApplicable = Math.addExact(summary.notApplicable, 1)
            iterator.remove()
        }
    }
    private fun summarySnapshots() = summaries.map { (kind, value) -> PlaybackRetirementSummary(kind, value.quiescent,
        value.notApplicable, value.failed, value.digest.joinToString("") { "%02x".format(it.toInt() and 255) }) }
    private fun publish() {
        val snapshot = records.values.map { PlaybackParticipantSnapshot(it.id, it.generation, it.kind, it.state, it.reason, it.failureObserved, it.loopPending) }
        val completed = summarySnapshots()
        val knownKinds = snapshot.map { it.kind }.toSet() + completed.map { it.kind }
        val cleanupReady = admissionSealed && requiredKinds.all { it in knownKinds } &&
            snapshot.all { it.state == PlaybackParticipantState.QUIESCENT || it.state == PlaybackParticipantState.NOT_APPLICABLE }
        val outcome = when {
            snapshot.any { it.failureObserved } || completed.any { it.failedCount > 0 } -> PlaybackRetirementOutcome.FAILED
            cleanupReady -> PlaybackRetirementOutcome.SUCCEEDED
            else -> PlaybackRetirementOutcome.UNRESOLVED
        }
        mutable.value = PlaybackRetirementSnapshot(generation, admissionSealed, java.util.Collections.unmodifiableList(snapshot),
            java.util.Collections.unmodifiableList(completed), outcome, cleanupReady, manifest)
    }
}

/** Immutable per-instance authority, safe to retain through late asynchronous completion. */
class PlaybackRetirementTicket internal constructor(private val registry: PlaybackRetirementRegistry,
    internal val id: Long, internal val generation: Long) {
    /** Only before an admitted attempt actually invokes its resource factory. */
    fun notApplicable() = registry.update(this, PlaybackParticipantState.NOT_APPLICABLE, null)
    fun releaseRequested() = registry.update(this, PlaybackParticipantState.RELEASE_REQUESTED, null)
    fun quiescent() = registry.update(this, PlaybackParticipantState.QUIESCENT, null)
    /** Actual completion of this participant's Looper callbacks; resource status stays independent. */
    fun loopWorkDone() = registry.loopWorkDone(this)
    fun diagnostic(reason: String) = registry.note(this, reason)
    fun failed(reason: String) = registry.update(this, PlaybackParticipantState.FAILED, reason)
    fun unknown(reason: String) = registry.update(this, PlaybackParticipantState.UNKNOWN, reason)
}

/** Implemented by a scoped native component to receive its exact per-player registry. */
interface PlaybackRetirementRegistryConsumer {
    fun bindPlaybackRetirement(registry: PlaybackRetirementRegistry)
    fun onPlaybackReleaseRequested() = Unit
}

/** A scoped binding can acknowledge its own close only after every owned period retires. */
interface PlaybackRetirementBindingConsumer {
    fun bindBindingRetirement(ticket: PlaybackRetirementTicket)
}

internal object PlaybackRetirementIds {
    private val next = java.util.concurrent.atomic.AtomicLong()
    fun next(): Long {
        val value = next.incrementAndGet()
        check(value > 0) { "playback retirement generation exhausted" }
        return value
    }
}

/** Core-issued authority for a 1.4 reservation cancelled before Player construction. */
class PlaybackPrebuildRetirement private constructor() {
    private val registry = PlaybackRetirementRegistry(PlaybackRetirementIds.next())
    private val command = registry.register("COMMAND_CALLBACKS")
    private val loop = registry.register("PLAYBACK_LOOP")
    val snapshots: StateFlow<PlaybackRetirementSnapshot> = registry.snapshots
    init {
        for (kind in listOf("PLAYER_RELEASE", "STOCK_SOURCE", "RENDERER_SINK", "AUDIO_OUTPUT", "EXTENSION_BINDING"))
            registry.fixed(kind, PlaybackParticipantState.NOT_APPLICABLE)
    }
    fun closeAdmission() { registry.seal(); command.releaseRequested(); loop.releaseRequested() }
    fun commandFinished() = command.quiescent()
    fun noThreadCreated() = loop.notApplicable()
    fun threadStopped() = loop.quiescent()
    fun threadUnknown(reason: String) = loop.unknown(reason)
    companion object { fun create(): PlaybackPrebuildRetirement = PlaybackPrebuildRetirement() }
}
