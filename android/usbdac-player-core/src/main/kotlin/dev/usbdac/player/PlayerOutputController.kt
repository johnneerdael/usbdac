package dev.usbdac.player

import dev.usbdac.media3.*

import android.content.Context
import dev.usbdac.DacErrorCode
import dev.usbdac.DacEvent
import dev.usbdac.DacException
import dev.usbdac.DacVolume
import dev.usbdac.OutputChange
import dev.usbdac.OutputSelector
import dev.usbdac.PcmOutput
import dev.usbdac.SelectedOutput
import dev.usbdac.StreamRequest
import dev.usbdac.WriteFormat
import dev.usbdac.ProtectedUsbOpenResult
import dev.usbdac.UsbHostHandBack
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlin.math.log10

internal sealed interface ProtectedPcmOpenOutcome {
    data class Opened(val output: OpenedOutput, val wireToSource: List<Int>) : ProtectedPcmOpenOutcome
    data class CleanRefusal(val cause: Throwable) : ProtectedPcmOpenOutcome
    data class Retiring(val cause: Throwable, val handBack: StateFlow<UsbHostHandBack>) : ProtectedPcmOpenOutcome
    data class Unresolved(val cause: Throwable) : ProtectedPcmOpenOutcome
}

internal sealed interface TemporaryUsbHandBackOutcome {
    data class Retiring(val session: dev.usbdac.DacSession, val handBack: StateFlow<UsbHostHandBack>, val closeFailure: Throwable?) : TemporaryUsbHandBackOutcome
    data class Unresolved(val cause: Throwable) : TemporaryUsbHandBackOutcome
}

internal sealed interface PlayerDeviceControlResult {
    val generation: Long?
    data class Applied(override val generation: Long) : PlayerDeviceControlResult
    data class Superseded(override val generation: Long?, val message: String) : PlayerDeviceControlResult
    data class Unavailable(override val generation: Long?, val message: String) : PlayerDeviceControlResult
    data class Unsupported(override val generation: Long?, val message: String) : PlayerDeviceControlResult
    data class Rejected(override val generation: Long?, val message: String) : PlayerDeviceControlResult
}

private fun samePlayerAttachment(a: dev.usbdac.DacDeviceInfo, b: dev.usbdac.DacDeviceInfo): Boolean =
    (a.device === b.device || a.device == b.device) && a.device.deviceId == b.device.deviceId &&
        a.deviceName == b.deviceName && a.vendorId == b.vendorId && a.productId == b.productId

// region controller-head
/**
 * Owns the selector and the output in use for the whole process, and tells the rest of the app what
 * happened. The service creates it once; the settings screen reads [selected] and [notice].
 */
class PlayerOutputController internal constructor(
    private val context: Context,
    policy: dev.usbdac.OutputPolicy,
    private val scope: CoroutineScope,
    private val selectorFactory: (Context, dev.usbdac.OutputPolicy) -> OutputSelector,
    private val routeState: PlaybackRouteState? = null,
) : LayoutAwareOutputSource, PlayerRolloverOutputSource, PlayerPcmOriginOutputCapability {
    constructor(context: Context, policy: dev.usbdac.OutputPolicy, scope: CoroutineScope) :
        this(context, policy, scope, { app, outputPolicy -> OutputSelector(app, outputPolicy) })
    private val lock = Any()
    private var pcmProfile: dev.passage.profiles.PlayerPcmProfileBinding? = null
    internal fun installPcmProfile(binding: dev.passage.profiles.PlayerPcmProfileBinding) = synchronized(lock) {
        check(current == null && pcmProfile == null)
        pcmProfile = binding
    }
    private val selectors = MutableStateFlow(selectorFactory(context, routeState?.appliedRoute()?.policy ?: freezeOutputPolicy(policy)))
    private var activePolicy = routeState?.appliedRoute()?.policy ?: freezeOutputPolicy(policy)
    @Volatile
    private var supportSnapshot = selectors.value.pcmSupportSnapshot()
    private var current: OpenedOutput? = null
    private var finalOriginalPending: OpenedOutput? = null
    private var committedOutputGeneration: Long = 0
    private var currentMapped = false
    private var mappedRetirementFailure: Throwable? = null
    private var protectedOpenPending: StateFlow<UsbHostHandBack>? = null
    private var protectedOpenUnresolved: Throwable? = null
    private var protectedOpened: OpenedOutput? = null
    private var watching: Job? = null
    private var volumeWatching: Job? = null
    internal val logicalVolume = LogicalDacVolumeSession()
    private val attachmentGenerations = PlayerAttachmentGenerations(context) { attachment, generation ->
        synchronized(lock) {
            val belongsToCurrentGeneration = logicalVolume.current()?.attachmentGeneration == generation
            logicalVolume.markAttachmentGone(attachment, generation)
            if (belongsToCurrentGeneration) current?.selected?.volume?.invalidatePlayerFence()
        }
    }
    private val playerDacOwner = PlayerDacSessionOwner()
    private var originalControlOwner: dev.usbdac.PlayerOriginalOwner? = null
    private var originalOwnerRegistry: PlaybackRetirementRegistry? = null
    private var originalOwnerTicket: PlaybackRetirementTicket? = null
    private var originalOwnerReleaseStarted = false
    internal fun bindOriginalOwnerRetirement(registry: PlaybackRetirementRegistry) = synchronized(lock) {
        check(originalOwnerRegistry == null && originalControlOwner == null)
        originalOwnerRegistry = registry
    }
    private val originalOpenScope = dev.usbdac.PlayerOriginalOpenScope(
        owner = { synchronized(lock) {
            originalControlOwner ?: run {
                val ticket = originalOwnerRegistry?.register("PLAYER_ORIGINAL_OWNER")
                try { dev.usbdac.PlayerOriginalOwner.create().also { originalControlOwner = it; originalOwnerTicket = ticket } }
                catch (failure: Throwable) { ticket?.unknown("Player original owner creation disposition unknown"); throw failure }
            }
        } },
        attachmentGeneration = { attachmentGenerations.generation(it) },
        claim = { device, generation -> logicalVolume.originalClaim(device, generation) },
    )
    private data class DsdOwner(val token: Any, val plan: Any, val revision: Long, val selected: SelectedOutput)
    private var playerDsdPlan: Triple<Any, Long, dev.usbdac.DacDeviceInfo>? = null
    private var playerDsdOwner: DsdOwner? = null
    private var playerDsdPending: Pair<Any, dev.usbdac.DacDeviceInfo>? = null
    private var playerDsdPendingGeneration: Long? = null
    private var playerDsdPendingSelector: OutputSelector? = null
    private var playerDsdPriorReopen: PlayerDacSessionOwner.ReopenContext? = null
    private var playerDsdFinalRequested = false
    private var playerDsdContinuationRequested = false
    private data class AndroidFence(val fence: ObservedAndroidAudioOutputProvider.PlayerRetirementFence, val deadline: Long, val generation: Long)
    private val playerAndroidFences = ArrayList<AndroidFence>()
    private var playerAndroidGeneration = 0L
    private var playerAndroidActive = false
    private var playerAndroidFinalPending = false
    private fun closeReceiptScopeIfSettled() {
        if (playerDacOwner.disposed && playerDacOwner.retiring == null && playerDacOwner.activeOwner == null &&
            playerDsdOwner == null && playerDsdPending == null && !playerDacOwner.stagedRetirementPending &&
            !playerAndroidActive && playerAndroidFences.isEmpty() && current == null && protectedOpenPending == null && protectedOpenUnresolved == null) {
            val owner = originalControlOwner
            if (owner == null) { attachmentGenerations.close(); playerDacOwner.receiptScope.cancel(); return }
            if (originalOwnerReleaseStarted) return
            originalOwnerReleaseStarted = true
            val ticket = originalOwnerTicket
            ticket?.releaseRequested()
            playerDacOwner.receiptScope.launch {
                try {
                    owner.close()
                    val deadline = System.nanoTime() + 5_000_000_000L
                    while (!owner.isRetired && System.nanoTime() < deadline) kotlinx.coroutines.delay(20)
                    if (!owner.isRetired) { ticket?.unknown("Player original owner retirement unresolved"); return@launch }
                    ticket?.quiescent()
                    synchronized(lock) { if (originalControlOwner === owner) originalControlOwner = null; closeReceiptScopeIfSettled() }
                } catch (failure: Throwable) { ticket?.unknown("Player original owner retirement failed: ${failure.javaClass.simpleName}") }
            }
        }
    }
    internal fun noteAndroidActive() = synchronized(lock) { playerAndroidActive = true; playerAndroidGeneration++ }
    internal fun noteAndroidRetirement(retirement: PlayerAndroidRetirement) {
        noteAndroidRetirement(ObservedAndroidAudioOutputProvider.PlayerRetirementFence {
            when (retirement.status()) {
                PlayerAndroidRetirementState.PENDING -> ObservedAndroidAudioOutputProvider.PlayerFenceState.PENDING
                PlayerAndroidRetirementState.RELEASED -> ObservedAndroidAudioOutputProvider.PlayerFenceState.RELEASED
                PlayerAndroidRetirementState.UNRESOLVED -> ObservedAndroidAudioOutputProvider.PlayerFenceState.UNRESOLVED
            }
        })
    }

    internal fun noteAndroidRetirement(fence: ObservedAndroidAudioOutputProvider.PlayerRetirementFence) {
        val record = synchronized(lock) {
            AndroidFence(fence, System.nanoTime() + 5_000_000_000L, playerAndroidGeneration).also(playerAndroidFences::add)
        }
        playerDacOwner.receiptScope.launch {
            while (fence.status() == ObservedAndroidAudioOutputProvider.PlayerFenceState.PENDING) kotlinx.coroutines.delay(20)
            if (fence.status() == ObservedAndroidAudioOutputProvider.PlayerFenceState.UNRESOLVED) {
                synchronized(lock) { protectedOpenUnresolved = IllegalStateException("Android output retirement proof unavailable") }
                return@launch
            }
            synchronized(lock) {
                if (playerAndroidFences.remove(record)) {
                    if (record.generation == playerAndroidGeneration && playerAndroidFences.isEmpty()) playerAndroidActive = false
                    if (playerAndroidFinalPending && !playerAndroidActive && playerAndroidFences.isEmpty()) {
                        logicalVolume.current()?.let { logicalVolume.finish(it.generation, it.handBack) }
                        playerDacOwner.reopen = null; playerAndroidFinalPending = false
                    }
                    closeReceiptScopeIfSettled()
                }
            }
        }
    }
    internal val playerDsdBinding: PlayerDsdRolloverBinding = object : PlayerDsdRolloverBinding {
        override fun originalOpenScope(activationToken: Any): dev.usbdac.PlayerOriginalOpenScope = synchronized(lock) {
            check(playerDsdPending?.first === activationToken)
            originalOpenScope
        }
        override fun beforeOpen(planIdentity: Any, selector: OutputSelector, dac: dev.usbdac.DacDeviceInfo,
            policyRevision: Long, activationToken: Any): OutputSelector = synchronized(lock) {
            requireRetiredMapping()
            check(playerAndroidFences.all { it.fence.status() == ObservedAndroidAudioOutputProvider.PlayerFenceState.RELEASED }) { "Android output retirement is not complete" }
            check(playerDsdPending == null && playerDsdOwner == null && current == null && playerDacOwner.retained == null &&
                playerDacOwner.retiring == null && playerDacOwner.reopenAttempt == null && pendingPolicy == null)
            val planPolicy = selector.policy
            check(planPolicy.allowDirectUsb && (planPolicy.force == null || planPolicy.force == dev.usbdac.OutputKind.DIRECT_USB))
            check(selector.directUsbAttachmentAdmission(dac) == OutputSelector.DirectUsbAdmission.PERMITTED_CANDIDATE)
            val applied = routeState?.appliedRoute()
            if (applied?.mode == PlaybackRouteMode.SDK_PCM || applied?.mode == PlaybackRouteMode.MIXED_DIGITAL && applied?.policy != null)
                check(planPolicy == activePolicy) { "DSD plan conflicts with Player route policy" }
            val previous = playerDsdPlan
            val snapshot = logicalVolume.current()
            if (snapshot != null && !snapshot.attachmentLost && snapshot.attachmentGeneration == attachmentGenerations.generation(dac) && previous != null && samePlayerAttachment(snapshot.attachment, dac))
                check(previous.first === planIdentity && previous.second == policyRevision && samePlayerAttachment(previous.third, dac))
            val keep = snapshot != null && !snapshot.attachmentLost && snapshot.attachmentGeneration == attachmentGenerations.generation(dac) && samePlayerAttachment(snapshot.attachment, dac)
            if (keep) check(logicalVolume.reopenPolicy(dac, planPolicy, attachmentGenerations.generation(dac)) != null) { "prior DAC hand-back is not complete" }
            playerDsdPriorReopen = playerDacOwner.reopen
            playerDacOwner.reopen = null; playerDacOwner.allowSuccessorRebind = false
            playerDsdPending = activationToken to dac
            playerDsdPendingGeneration = attachmentGenerations.generation(dac)
            playerDsdPlanPending = planIdentity to policyRevision
            (if (keep) selector.playerKeepReopenSelector() else selector).also { playerDsdPendingSelector = it }
        }

        override fun adoptOpened(selected: SelectedOutput, layout: dev.usbdac.SelectedDsdLayout, activationToken: Any) {
            val session = checkNotNull(selected.session)
            val volume = checkNotNull(selected.volume)
            val pending = synchronized(lock) {
                val value = checkNotNull(playerDsdPending)
                check(value.first === activationToken && samePlayerAttachment(value.second, session.info) &&
                    playerDsdPendingGeneration == attachmentGenerations.generation(session.info) && layout.belongsTo(selected))
                value
            }
            val observed = volume.readPlayerBoundary(playerDacOwner.token, playerVolumeIntent.incrementAndGet())
                .get(5, java.util.concurrent.TimeUnit.SECONDS)
            check(observed.writeSequenceAtEnqueue == observed.writeSequenceAtReadback && observed.writeSequenceAtReadback == volume.playerWriteSequence())
            val prior = logicalVolume.current()
            var initialApplied: dev.usbdac.PlayerVolumeBoundary? = null
            if (prior != null && !prior.attachmentLost && prior.attachmentGeneration == attachmentGenerations.generation(session.info) && samePlayerAttachment(prior.attachment, session.info)) {
                if (logicalVolume.fallbackIntentChanged()) {
                    val currentIntent = checkNotNull(logicalVolume.current())
                    val target = logicalVolume.reopenTargetDb(session) ?: throw DacException(DacErrorCode.VOLUME_UNAVAILABLE, "DSD gain target unavailable")
                    if (currentIntent.playerGain * currentIntent.duck == 0f && !currentIntent.muted)
                        throw DacException(DacErrorCode.VOLUME_UNAVAILABLE, "zero player gain requires a confirmed mute path")
                    val applied = volume.applyPlayerBoundary(playerDacOwner.token, playerVolumeIntent.incrementAndGet(),
                        observed.writeSequenceAtReadback, observed.state, target, currentIntent.muted.takeIf { volume.hasMute })
                        .get(5, java.util.concurrent.TimeUnit.SECONDS)
                    check(applied.writeSequenceAtReadback == volume.playerWriteSequence())
                    logicalVolume.observeAppliedReopen(session, applied.state)
                } else logicalVolume.observeUnchangedReopen(session)
            } else {
                val gain = synchronized(lock) { multiplier }
                if (gain != 1f) {
                    if (gain <= 0f && !volume.hasMute) throw DacException(DacErrorCode.VOLUME_UNAVAILABLE, "original DSD zero gain is unavailable")
                    val target = if (gain <= 0f) observed.state.db else observed.state.db + 20.0 * log10(gain.toDouble())
                    if (!target.isFinite() || target !in volume.range.minDb..volume.range.maxDb)
                        throw DacException(DacErrorCode.VOLUME_UNAVAILABLE, "original DSD gain is unavailable")
                    initialApplied = volume.applyPlayerBoundary(playerDacOwner.token, playerVolumeIntent.incrementAndGet(),
                        observed.writeSequenceAtReadback, observed.state, target, true.takeIf { gain <= 0f }).get(5, java.util.concurrent.TimeUnit.SECONDS)
                }
            }
            synchronized(lock) {
                check(playerDsdPending === pending && current == null && pendingPolicy == null)
                val plan = checkNotNull(playerDsdPlanPending)
                playerDsdPlan = Triple(plan.first, plan.second, session.info)
                val ownerSelector = checkNotNull(playerDsdPendingSelector)
                ownerSelector.reservePlayerOutput(selected, playerDacOwner.token)
                playerDsdPlanPending = null; playerDsdPending = null; playerDsdPendingGeneration = null; playerDsdPendingSelector = null
                playerDsdPriorReopen = null
                playerDsdOwner = DsdOwner(activationToken, plan.first, plan.second, selected)
                adopt(selected, layout.request, applyVolume = false, ownerSelector = ownerSelector)
                initialApplied?.let { logicalVolume.observedHardware(session, it.state, multiplier.takeIf { value -> value > 0f }, observed.state.db) }
                if (multiplier <= 0f && observed.state.muted == false && initialApplied?.state?.muted == true) clearTransientMuteSession = session
            }
        }

        override fun openFailed(failure: Throwable, cleanup: dev.usbdac.PlayerOpenCleanup, activationToken: Any) {
            synchronized(lock) { if (playerDsdPending?.first !== activationToken) return }
            when (cleanup) {
                dev.usbdac.PlayerOpenCleanup.NoResources -> synchronized(lock) {
                    playerDsdPending = null; playerDsdPendingGeneration = null; playerDsdPendingSelector = null; playerDsdPlanPending = null
                    if (playerDsdFinalRequested) logicalVolume.current()?.let { logicalVolume.finish(it.generation, it.handBack) }
                    playerDacOwner.reopen = if (playerDsdFinalRequested) null else playerDsdPriorReopen
                    playerDacOwner.allowSuccessorRebind = playerDacOwner.reopen != null; playerDsdPriorReopen = null
                    playerDsdFinalRequested = false; playerDsdContinuationRequested = false
                    closeReceiptScopeIfSettled()
                }
                is dev.usbdac.PlayerOpenCleanup.Unresolved -> synchronized(lock) { protectedOpenUnresolved = cleanup.cause }
                is dev.usbdac.PlayerOpenCleanup.Receipt -> playerDacOwner.receiptScope.launch {
                    val state = cleanup.state.first { it is UsbHostHandBack.Released || it is UsbHostHandBack.Detached || it is UsbHostHandBack.Failed }
                    synchronized(lock) {
                        if (state == UsbHostHandBack.Released || state is UsbHostHandBack.Detached && state.detail == null) {
                            playerDsdPending = null; playerDsdPendingGeneration = null; playerDsdPendingSelector = null; playerDsdPlanPending = null
                            if (playerDsdFinalRequested) logicalVolume.current()?.let { logicalVolume.finish(it.generation, it.handBack) }
                            playerDacOwner.reopen = if (playerDsdFinalRequested) null else playerDsdPriorReopen
                            playerDacOwner.allowSuccessorRebind = playerDacOwner.reopen != null; playerDsdPriorReopen = null
                            playerDsdFinalRequested = false; playerDsdContinuationRequested = false
                            closeReceiptScopeIfSettled()
                        } else protectedOpenUnresolved = IllegalStateException("DSD open cleanup failed: $state", failure)
                    }
                }
            }
        }

        override fun retireOpened(selected: SelectedOutput, terminal: Boolean, continuation: Boolean, activationToken: Any): StateFlow<UsbHostHandBack> {
            val session = checkNotNull(selected.session)
            val state = synchronized(lock) {
                check(playerDsdOwner?.let { it.token === activationToken && it.selected === selected } == true)
                Triple(!playerDsdFinalRequested && (terminal && continuation || playerDsdContinuationRequested),
                    logicalVolume.current(), playerDacOwner.activeOwner)
            }
            val (effectiveContinuation, logical, owner) = state
            if (!effectiveContinuation && logical?.handBack == dev.usbdac.HandBack.RESTORE_ORIGINAL && owner != null) {
                val opened = synchronized(lock) {
                    val value = checkNotNull(current).also { check(it.selected === selected) }
                    check(finalOriginalPending == null); finalOriginalPending = value; value
                }
                return retireFinalOriginal(opened, owner, logical)
            }
            val settled = MutableStateFlow<UsbHostHandBack>(UsbHostHandBack.Pending)
            try {
                playerDacOwner.retirementExecutor.execute {
                    try {
                        if (!terminal) selected.stream?.terminateForPlayerHandBack()
                        if (effectiveContinuation) {
                            normalizeTemporaryGain(session)
                            try { normalizeClearTransientMute(session) } catch (_: Throwable) {
                                logicalVolume.recordGainNormalization(LogicalDacVolumeSession.GainNormalization.LIMITED)
                            }
                            syncOriginalFenceBeforeHandBack(session)
                            logicalVolume.beginTemporaryHandBack(session)
                        }
                        selected.closeForTemporaryAndroidHandBack(session.info)
                        val receipt = session.usbHandBack
                        playerDacOwner.receiptScope.launch {
                            val terminalState = receipt.first { it is UsbHostHandBack.Released || it is UsbHostHandBack.Detached || it is UsbHostHandBack.Failed }
                            val clean = terminalState == UsbHostHandBack.Released || terminalState is UsbHostHandBack.Detached && terminalState.detail == null
                            if (clean) {
                                try {
                                    if (terminalState is UsbHostHandBack.Detached) attachmentGenerations.markGone(session.info)
                                    owner?.completeRelease()
                                    synchronized(lock) {
                                        val finalNow = !effectiveContinuation || playerDsdFinalRequested
                                        if (finalNow) logicalVolume.current()?.let { logicalVolume.finish(it.generation, it.handBack) }
                                        if (current?.selected === selected) { current = null; mutableSelected.value = null; (volume as MutableStateFlow).value = null }
                                        if (playerDacOwner.activeOwner === owner) playerDacOwner.activeOwner = null
                                        watching?.cancel(); watching = null; volumeWatching?.cancel(); volumeWatching = null
                                        playerDsdOwner = null
                                        if (!finalNow && terminalState == UsbHostHandBack.Released) {
                                            playerDacOwner.reopen = PlayerDacSessionOwner.ReopenContext(session, null, 0L)
                                            playerDacOwner.allowSuccessorRebind = true
                                        }
                                        playerDsdFinalRequested = false; playerDsdContinuationRequested = false
                                        closeReceiptScopeIfSettled()
                                    }
                                    settled.value = terminalState
                                } catch (failure: Throwable) {
                                    synchronized(lock) { protectedOpenUnresolved = failure }
                                    settled.value = UsbHostHandBack.Failed(failure.message ?: failure.javaClass.simpleName)
                                }
                            } else { synchronized(lock) { protectedOpenUnresolved = IllegalStateException("DSD retirement failed: $terminalState") }; settled.value = terminalState }
                        }
                    } catch (failure: Throwable) {
                        synchronized(lock) { protectedOpenUnresolved = failure }
                        settled.value = UsbHostHandBack.Failed(failure.message ?: failure.javaClass.simpleName)
                    }
                }
            } catch (failure: Throwable) { synchronized(lock) { protectedOpenUnresolved = failure }; settled.value = UsbHostHandBack.Failed(failure.message ?: failure.javaClass.simpleName) }
            return settled
        }
    }
    private var playerDsdPlanPending: Pair<Any, Long>? = null
    private val playerVolumeIntent = java.util.concurrent.atomic.AtomicLong()
    private data class ClearGainWork(val output: OpenedOutput, val intent: LogicalDacVolumeSession.Snapshot,
        val sequence: Long, val result: java.util.concurrent.CompletableFuture<PlayerDeviceControlResult>, val deadlineNs: Long)
    private var clearGainWork: ClearGainWork? = null
    private var clearTransientMuteSession: dev.usbdac.DacSession? = null
    private val logicalVolumeListeners = java.util.concurrent.CopyOnWriteArrayList<(LogicalDacVolumeSession.Snapshot) -> Unit>()
    internal fun observeLogicalVolume(listener: (LogicalDacVolumeSession.Snapshot) -> Unit): AutoCloseable {
        logicalVolumeListeners.add(listener)
        return AutoCloseable { logicalVolumeListeners.remove(listener) }
    }
    private fun notifyLogicalVolume(snapshot: LogicalDacVolumeSession.Snapshot) {
        logicalVolumeListeners.forEach { it(snapshot) }
    }
    private data class PendingPolicy(val revision: Long, val policy: dev.usbdac.OutputPolicy,
        var prepared: Pair<OutputSelector, OutputSelector.PcmSupportSnapshot>? = null)
    private var pendingPolicy: PendingPolicy? = null
    private var multiplier = 1f
    private var levelBeforeDucking: Double? = null
    private val loss = RouteLossLatch()
    internal var onDeviceLost: ((OpenedOutput) -> Unit)? = null

    @Volatile
    private var lookAgain = false

    val volume: StateFlow<DacVolume?> = MutableStateFlow(null)

    private val mutableSelected = MutableStateFlow<SelectedOutput?>(null)

    /** The library's output while one is open: its decision, its volume and its bit-perfect state. */
    val selected: StateFlow<SelectedOutput?> get() = mutableSelected

    private val mutableNotice = MutableStateFlow<String?>(null)

    /** A sentence for the listener, such as why playback paused. */
    val notice: StateFlow<String?> get() = mutableNotice

    private val mutableEvents = MutableSharedFlow<DacEvent>(extraBufferCapacity = 16)

    /** The events of the open DAC session: `DeviceLost`, `StreamFailed`, `LostFrames`, `Underrun`. */
    val events: SharedFlow<DacEvent> get() = mutableEvents

    /** A DAC attached, detached or allowed, or a route that came or went. Debounce it. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val changes: Flow<OutputChange> = selectors.flatMapLatest { it.changes }

    /** Takes effect at the next flush or format change, never in the middle of a track. */
    fun apply(policy: dev.usbdac.OutputPolicy) = synchronized(lock) {
        if (policy.force == dev.usbdac.OutputKind.DIRECT_USB) logicalVolume.authorizeDeferredReacquisition()
        val snapshot = routeState?.stageSdkPolicy(policy)
        pendingPolicy = PendingPolicy(snapshot?.revision ?: 0L, snapshot?.policy ?: freezeOutputPolicy(policy))
        lookAgain = true
    }

    private fun applyPendingAtBoundary() {
        val pending = pendingPolicy ?: return
        requireRetiredMapping()
        val (selector, snapshot) = preparePending(pending)
        if (routeState != null) {
            checkNotNull(routeState.applyPending(pending.revision) {
                selectors.value = selector
                supportSnapshot = snapshot
                activePolicy = pending.policy
            }) { "Output route changed during policy application" }
        } else {
            selectors.value = selector
            supportSnapshot = snapshot
            activePolicy = pending.policy
        }
        pendingPolicy = null
        loss.reset()
    }

    private fun preparePending(pending: PendingPolicy): Pair<OutputSelector, OutputSelector.PcmSupportSnapshot> {
        pending.prepared?.let { return it }
        val selector = selectorFactory(context, pending.policy)
        return (selector to selector.pcmSupportSnapshot()).also { pending.prepared = it }
    }

    private fun requireRetiredMapping() {
        protectedOpenUnresolved?.let { throw DacException(DacErrorCode.INVALID_STATE, "output retirement remains unresolved", it) }
        protectedOpenPending?.let { receipt ->
            when (val state = receipt.value) {
                UsbHostHandBack.Released -> protectedOpenPending = null
                is UsbHostHandBack.Detached -> if (state.detail == null) protectedOpenPending = null else
                    throw DacException(DacErrorCode.INVALID_STATE, "USB retirement failed: ${state.detail}")
                else -> throw DacException(DacErrorCode.INVALID_STATE, "USB retirement remains pending")
            }
        }
        if (mappedRetirementFailure != null || (currentMapped && current?.selected?.hasUnresolvedRetirement == true)) {
            throw DacException(DacErrorCode.INVALID_STATE, "mapped output retirement remains unresolved")
        }
    }

    /** Monotonic count of outputs adopted by this controller; a diagnostic, not an open authority. */
    fun outputCommitGeneration(): Long = synchronized(lock) { committedOutputGeneration }

    /** Read this controller's configured selector without opening an output or requesting permission. */
    fun directUsbAdmission(): OutputSelector.DirectUsbAdmission = synchronized(lock) {
        selectors.value.directUsbAdmission()
    }

    /** Call when [changes] fires. */
    fun onChanged() = synchronized(lock) {
        selectors.value.invalidatePcmSupport()
        supportSnapshot = selectors.value.pcmSupportSnapshot()
        pendingPolicy?.prepared = null
        lookAgain = true
    }

    override fun takeLookAgain(): Boolean = synchronized(lock) {
        val changed = lookAgain
        lookAgain = false
        changed
    }

    override fun queryOriginOutput(format: androidx.media3.common.Format, layout: PcmLayoutDescriptor?,
        numericKind: NativePcmNumericKind, validBits: Int?): PlayerPcmOriginAdmission = synchronized(lock) {
        val selected = current?.selected ?: return PlayerPcmOriginAdmission.WAITING
        if (selected.session == null || selected.stream == null || selected.hasUnresolvedRetirement || !selected.playerOriginReceiptAvailable())
            return PlayerPcmOriginAdmission.UNAVAILABLE
        val opened = current ?: return PlayerPcmOriginAdmission.WAITING
        if (opened.request.sampleRate != format.sampleRate || opened.request.channels != format.channelCount ||
            layout != null && !currentMapped) return PlayerPcmOriginAdmission.WAITING
        if (selected.decision.conversion != null && selected.playerPcmTransformProgress() == null) return PlayerPcmOriginAdmission.UNAVAILABLE
        PlayerPcmOriginAdmission.AVAILABLE
    }

    override fun formatSupport(request: StreamRequest): OutputSupport = synchronized(lock) { if (request.channels > 2)
        OutputSupport(OutputFormatSupport.UNSUPPORTED, request, reason = "named layout requires an explicitly selected constrained output") else when (supportSnapshot.support(request)) {
        OutputSelector.PcmSupport.DIRECT -> OutputSupport(OutputFormatSupport.DIRECT, request, request, "cached USB alternate")
        OutputSelector.PcmSupport.WITH_PROCESSING -> OutputSupport(OutputFormatSupport.WITH_TRANSCODING, request)
        OutputSelector.PcmSupport.UNKNOWN -> OutputSupport(OutputFormatSupport.UNKNOWN, request)
        OutputSelector.PcmSupport.UNSUPPORTED -> OutputSupport(OutputFormatSupport.UNSUPPORTED, request)
    } }
    // endregion

    // region controller-open
    /** Called only for the router's selected, naturally ended predecessor and pending successor. */
    private fun pendingAndroidPolicy(): PendingPolicy? = pendingPolicy?.takeIf {
        it.policy.force == dev.usbdac.OutputKind.ANDROID_STANDARD || !it.policy.allowDirectUsb && it.policy.force == null
    }
    internal fun wantsClearAndroidHandOff(): Boolean = synchronized(lock) {
        pendingAndroidPolicy() != null && current?.selected?.session != null && protectedOpened == null
    }
    internal fun wantsClearDirectReselection(): Boolean = synchronized(lock) {
        pendingPolicy?.policy?.let { it.allowDirectUsb && (it.force == null || it.force == dev.usbdac.OutputKind.DIRECT_USB) } == true
    }
    internal class ClearFailurePolicyTicket internal constructor(
        internal val active: Any, internal val pending: Any?, internal val intentGeneration: Long?,
        internal val revision: Long,
    ) { internal var committedActive: Any? = null }
    internal fun allowsClearFailureFallback(output: OpenedOutput): Boolean = synchronized(lock) {
        val pending = pendingPolicy
        current === output && protectedOpened !== output && activePolicy.force == null && activePolicy.downstreamLimits == null &&
            (pending == null || pendingAndroidPolicy() === pending && pending.policy.downstreamLimits == null) &&
            playerDacOwner.retained == null && playerDacOwner.retiring == null && output.selected?.session != null
    }
    internal fun clearFailurePolicyTicket(output: OpenedOutput): ClearFailurePolicyTicket? = synchronized(lock) {
        if (!allowsClearFailureFallback(output)) null
        else ClearFailurePolicyTicket(activePolicy, pendingPolicy, routeState?.intentGeneration(),
            pendingPolicy?.revision ?: routeState?.appliedRoute()?.revision ?: 0L)
    }
    internal fun commitClearFailurePolicy(ticket: ClearFailurePolicyTicket): Boolean = synchronized(lock) {
        if (!clearFailurePolicyCurrent(ticket) || ticket.committedActive != null) return false
        if (pendingPolicy != null) applyPendingAtBoundary()
        ticket.committedActive = activePolicy
        true
    }
    internal fun clearFailurePolicyCurrent(ticket: ClearFailurePolicyTicket): Boolean = synchronized(lock) {
        if (ticket.intentGeneration != routeState?.intentGeneration()) return false
        val committed = ticket.committedActive
        if (committed != null) return committed === activePolicy && pendingPolicy == null
        ticket.active === activePolicy && ticket.pending === pendingPolicy && activePolicy.force == null &&
            activePolicy.downstreamLimits == null && (pendingPolicy == null || pendingAndroidPolicy() === pendingPolicy)
    }
    internal data class FrozenFailedPcm(
        val output: OpenedOutput, val owner: dev.usbdac.PlayerOwnedOutputSession,
        val transfer: dev.usbdac.PlayerConverterTransfer?, val policy: ClearFailurePolicyTicket,
        val predecessorAccepted: Long, val predecessorPlayed: Long?,
    )

    /** Freeze only the currently adopted output and the exact source/policy ticket. */
    internal fun freezeFailedPcm(output: OpenedOutput, policy: ClearFailurePolicyTicket,
        snapshot: dev.usbdac.media3.PlayerPcmTrimSnapshot, sourceCurrent: () -> Boolean): FrozenFailedPcm? = synchronized(lock) {
        if (!sourceCurrent() || !clearFailurePolicyCurrent(policy) || !allowsClearFailureFallback(output)) return null
        val selected = output.selected ?: return null
        val owner = playerDacOwner.activeOwner ?: return null
        val revision = selected.playerMutationRevision() ?: return null
        val transfer = if (selected.decision.conversion != null) owner.freezeConverter(selected, revision) ?: return null else {
            if (!snapshot.physicalAcceptanceCertain || !owner.freezeFailedFramewise(selected, revision)) return null
            null
        }
        val accepted = transfer?.predecessorAcceptedWireFrames ?: snapshot.sourceFedFrames
        val played = transfer?.predecessorPlayedWireFrames ?: runCatching { selected.stream?.playedFrames }.getOrNull()?.takeIf { it in 0..accepted }
        playerDacOwner.failedClearRetiring = true
        val frozen = FrozenFailedPcm(output, owner, transfer, policy, accepted, played)
        try { logicalVolume.beginTemporaryHandBack(checkNotNull(selected.session)) } catch (failure: Throwable) {
            retireFrozenFailedPcm(frozen).whenComplete { _, _ -> runCatching { transfer?.cancelAfterRetirement() } }
            throw failure
        }
        frozen
    }

    /** Complete only after the exact transferred physical target and host session retire. */
    internal fun retireFrozenFailedPcm(frozen: FrozenFailedPcm): java.util.concurrent.CompletableFuture<PlayerPhysicalRetirement> {
        val result = java.util.concurrent.CompletableFuture<PlayerPhysicalRetirement>()
        try {
            playerDacOwner.retirementExecutor.execute {
                try {
                    val session = checkNotNull(frozen.output.selected?.session)
                    val normalize: () -> Unit = { normalizeTemporaryGain(session); try { normalizeClearTransientMute(session) }
                        catch (_: Throwable) { logicalVolume.recordGainNormalization(LogicalDacVolumeSession.GainNormalization.LIMITED) }
                        syncOriginalFenceBeforeHandBack(session) }
                    val receipt = frozen.transfer?.let { frozen.owner.retireConverter(it, normalize) }
                        ?: frozen.owner.retireFailedFramewise(normalize)
                    playerDacOwner.receiptScope.launch {
                        val state = receipt.first { it is UsbHostHandBack.Released || it is UsbHostHandBack.Detached || it is UsbHostHandBack.Failed }
                        try {
                            if (state is UsbHostHandBack.Detached) frozen.output.selected?.session?.info?.let(attachmentGenerations::markGone)
                            check((state == UsbHostHandBack.Released || state is UsbHostHandBack.Detached && state.detail == null) &&
                                (frozen.transfer?.let(frozen.owner::completeConverterRetirement) ?: run { frozen.owner.completeRelease(); true })) {
                                "transferred USB output retirement is unresolved"
                            }
                            synchronized(lock) {
                                check(current === frozen.output && playerDacOwner.activeOwner === frozen.owner)
                                current = null; mutableSelected.value = null; (volume as MutableStateFlow).value = null
                                playerDacOwner.activeOwner = null; playerDacOwner.failedClearRetiring = false
                                watching?.cancel(); watching = null; volumeWatching?.cancel(); volumeWatching = null
                            }
                            result.complete(PlayerPhysicalRetirement {
                                val terminal = receipt.value
                                terminal == UsbHostHandBack.Released || terminal is UsbHostHandBack.Detached && terminal.detail == null
                            })
                        } catch (failure: Throwable) { synchronized(lock) { protectedOpenUnresolved = failure }; result.completeExceptionally(failure) }
                    }
                } catch (failure: Throwable) { synchronized(lock) { protectedOpenUnresolved = failure }; result.completeExceptionally(failure) }
            }
        } catch (failure: Throwable) { synchronized(lock) { protectedOpenUnresolved = failure }; result.completeExceptionally(failure) }
        return result
    }

    internal fun beginFailedClearHandBack(output: OpenedOutput): java.util.concurrent.CompletableFuture<TemporaryUsbHandBackOutcome> {
        val result = java.util.concurrent.CompletableFuture<TemporaryUsbHandBackOutcome>()
        val selected = checkNotNull(output.selected)
        val session = checkNotNull(selected.session)
        val (owner, logicalFailure) = synchronized(lock) {
            val permitted = allowsClearFailureFallback(output)
            playerDacOwner.failedClearRetiring = true
            protectedOpenUnresolved = IllegalStateException("failed clear USB output is retiring")
            var failure: Throwable? = if (permitted) null else IllegalStateException("clear Android fallback authority changed")
            try { logicalVolume.beginTemporaryHandBack(session) } catch (error: Throwable) {
                if (failure == null) failure = error else failure?.addSuppressed(error)
            }
            playerDacOwner.activeOwner to failure
        }
        try {
            playerDacOwner.retirementExecutor.execute {
                var failure: Throwable? = logicalFailure
                try {
                    selected.stream?.terminateForPlayerHandBack()
                    normalizeTemporaryGain(session)
                    try { normalizeClearTransientMute(session) } catch (_: Throwable) {
                        logicalVolume.recordGainNormalization(LogicalDacVolumeSession.GainNormalization.LIMITED)
                    }
                    syncOriginalFenceBeforeHandBack(session)
                } catch (error: Throwable) { failure = error }
                try { selected.closeForTemporaryAndroidHandBack(session.info) } catch (error: Throwable) {
                    if (failure == null) failure = error else failure?.addSuppressed(error)
                }
                val receipt = session.usbHandBack
                if (receipt.value == UsbHostHandBack.Open) {
                    val unresolved = failure ?: IllegalStateException("failed output did not start USB retirement")
                    synchronized(lock) { protectedOpenUnresolved = unresolved }
                    result.complete(TemporaryUsbHandBackOutcome.Unresolved(unresolved))
                } else {
                    synchronized(lock) { protectedOpenPending = receipt; if (failure == null) protectedOpenUnresolved = null }
                    result.complete(TemporaryUsbHandBackOutcome.Retiring(session, receipt, failure))
                    playerDacOwner.receiptScope.launch {
                        val state = receipt.first { it is UsbHostHandBack.Released || it is UsbHostHandBack.Detached || it is UsbHostHandBack.Failed }
                        if (state == UsbHostHandBack.Released || state is UsbHostHandBack.Detached && state.detail == null) {
                            try {
                                if (state is UsbHostHandBack.Detached) attachmentGenerations.markGone(session.info)
                                owner?.completeRelease()
                                synchronized(lock) {
                                    if (playerDacOwner.failedClearFinalRequested)
                                        logicalVolume.current()?.let { logicalVolume.finish(it.generation, it.handBack) }
                                    if (current === output) { current = null; mutableSelected.value = null; (volume as MutableStateFlow).value = null }
                                    playerDacOwner.activeOwner = null; watching?.cancel(); watching = null; volumeWatching?.cancel(); volumeWatching = null
                                    playerDacOwner.failedClearRetiring = false; playerDacOwner.failedClearFinalRequested = false
                                    if (protectedOpenPending === receipt && protectedOpenUnresolved == null) protectedOpenPending = null
                                    closeReceiptScopeIfSettled()
                                }
                            } catch (error: Throwable) { synchronized(lock) { protectedOpenUnresolved = error } }
                        }
                    }
                }
            }
        } catch (failure: Throwable) { synchronized(lock) { protectedOpenUnresolved = failure }; result.complete(TemporaryUsbHandBackOutcome.Unresolved(failure)) }
        return result
    }
    internal fun clearHandoffFinalized(): Boolean = synchronized(lock) {
        if (playerDacOwner.retiring?.future?.isCompletedExceptionally == true)
            throw DacException(DacErrorCode.INVALID_STATE, "final DAC retirement failed")
        playerDacOwner.reading == null && playerDacOwner.retained == null && playerDacOwner.retiring == null && current == null
    }
    internal fun commitClearAndroidPolicy() = synchronized(lock) {
        check(pendingAndroidPolicy() != null); applyPendingAtBoundary()
        playerDacOwner.allowSuccessorRebind = playerDacOwner.reopen != null
    }

    internal fun preparePlayerRollover(sink: PlayerRolloverSink, successor: Any, revision: Long,
        allowAndroidPolicy: Boolean = false): PlayerBoundaryResult {
        val pending = synchronized(lock) {
            playerDacOwner.reading?.takeIf { it.successor === successor && it.boundary.revision == revision }
        }
        if (pending == null) {
            val boundary = sink.capturePlayerTerminalBoundary(revision) ?: return PlayerBoundaryResult.UNAVAILABLE
            val old = synchronized(lock) {
                val value = current
                if (value?.selected !== boundary.output || protectedOpened === value || pendingPolicy != null && (!allowAndroidPolicy || pendingAndroidPolicy() == null) ||
                    playerDacOwner.retained != null || playerDacOwner.retiring != null || loss.blocksOpen()) return PlayerBoundaryResult.UNAVAILABLE
                checkNotNull(value)
            }
            val selected = old.selected ?: return PlayerBoundaryResult.UNAVAILABLE
            val session = selected.session ?: return PlayerBoundaryResult.UNAVAILABLE
            val snapshot = logicalVolume.current() ?: return PlayerBoundaryResult.UNAVAILABLE
            val volume = selected.volume
            if (volume == null) {
                if (!allowAndroidPolicy) return PlayerBoundaryResult.UNAVAILABLE
                val owner = synchronized(lock) { playerDacOwner.activeOwner } ?: selectors.value.adoptPlayerOutput(checkNotNull(old.selected), playerDacOwner.token)
                val leg = try { owner.beginTransition(checkNotNull(old.selected), boundary) } catch (failure: Throwable) {
                    if (!owner.cancelAdoption()) failure.addSuppressed(IllegalStateException("Player output adoption remains unresolved"))
                    throw failure
                }
                synchronized(lock) {
                    playerDacOwner.retained = PlayerDacSessionOwner.Retained(old, boundary, successor, owner, leg, -1L, snapshot)
                    playerDacOwner.activeOwner = owner
                }
                sink.detachPlayerRetainedLeg(boundary)
                return PlayerBoundaryResult.RETAINED
            }
            val future = volume.readPlayerBoundary(playerDacOwner.token, revision)
            synchronized(lock) {
                if (current !== old || playerDacOwner.reading != null) { future.cancel(false); return PlayerBoundaryResult.UNAVAILABLE }
                playerDacOwner.reading = PlayerDacSessionOwner.Reading(old, boundary, successor, snapshot, future,
                    System.nanoTime() + 5_000_000_000L, androidPolicyRevision = if (allowAndroidPolicy) pendingAndroidPolicy()?.revision else null)
            }
            return PlayerBoundaryResult.WAIT
        }
        if (!pending.future.isDone) {
            if (System.nanoTime() >= pending.deadlineNs) {
                synchronized(lock) { playerDacOwner.cancelReading() }
                throw DacException(DacErrorCode.VOLUME_UNAVAILABLE, "DAC boundary readback timed out")
            }
            return PlayerBoundaryResult.WAIT
        }
        val observed = try { pending.future.getNow(null) } catch (_: Exception) { null }
        val selected = pending.old.selected ?: return PlayerBoundaryResult.UNAVAILABLE
        val volume = selected.volume ?: return PlayerBoundaryResult.UNAVAILABLE
        val session = selected.session ?: return PlayerBoundaryResult.UNAVAILABLE
        val unchanged = synchronized(lock) {
            val now = logicalVolume.current()
            current === pending.old && playerDacOwner.reading === pending &&
                (if (pending.androidPolicyRevision == null) pendingPolicy == null else pendingAndroidPolicy()?.revision == pending.androidPolicyRevision) && now != null &&
                now.generation == pending.logical.generation && now.playerGain == pending.logical.playerGain &&
                now.deviceLevel == pending.logical.deviceLevel && now.duck == pending.logical.duck && now.muted == pending.logical.muted &&
                observed != null && observed.writeSequenceAtEnqueue == observed.writeSequenceAtReadback &&
                observed.writeSequenceAtReadback == volume.playerWriteSequence() &&
                observed.lastLevelWrite?.failure == null && observed.lastMuteWrite?.failure == null &&
                selectors.value.directUsbAttachmentAdmission(session.info) == OutputSelector.DirectUsbAdmission.PERMITTED_CANDIDATE
        }
        if (!unchanged || observed == null) {
            val retry = synchronized(lock) {
                val now = logicalVolume.current()
                if (pending.attempt == 0 && now != null && now.generation == pending.logical.generation &&
                    current === pending.old && (if (pending.androidPolicyRevision == null) pendingPolicy == null else pendingAndroidPolicy()?.revision == pending.androidPolicyRevision) && System.nanoTime() < pending.deadlineNs) {
                    val next = volume.readPlayerBoundary(playerDacOwner.token, revision)
                    playerDacOwner.reading = pending.copy(logical = now, future = next, attempt = 1)
                    true
                } else { playerDacOwner.cancelReading(); false }
            }
            if (retry) return PlayerBoundaryResult.WAIT
            throw DacException(DacErrorCode.VOLUME_UNAVAILABLE, "DAC boundary readback changed or failed")
        }
        val previous = pending.logical.lastHardware
        if (previous == null || kotlin.math.abs(previous.db - observed.state.db) > volume.range.resDb.coerceAtLeast(0.01) ||
            previous.muted != observed.state.muted) {
            val levelWrite = observed.lastLevelWrite
            val muteWrite = observed.lastMuteWrite
            val lastLevel = levelWrite?.state
            val externalLevel = levelWrite?.ownerToken !== playerDacOwner.token || lastLevel == null ||
                kotlin.math.abs(lastLevel.db - observed.state.db) > volume.range.resDb.coerceAtLeast(0.01)
            val externalMute = muteWrite?.ownerToken !== playerDacOwner.token || muteWrite.state?.muted != observed.state.muted
            volume.excludePlayerOriginalControls(externalLevel, externalMute)
            logicalVolume.observePlayerBoundary(session, observed.state, externalLevel, externalMute)
        }
        val existingOwner = synchronized(lock) { playerDacOwner.activeOwner }
        val owner = existingOwner ?: selectors.value.adoptPlayerOutput(selected, playerDacOwner.token)
        val leg = try { owner.beginTransition(selected, pending.boundary) } catch (failure: Throwable) {
            if (existingOwner == null && !owner.cancelAdoption()) failure.addSuppressed(IllegalStateException("Player output adoption remains unresolved"))
            throw failure
        }
        synchronized(lock) {
            playerDacOwner.reading = null
            playerDacOwner.retained = PlayerDacSessionOwner.Retained(pending.old, pending.boundary, successor,
                owner, leg, observed.writeSequenceAtReadback, logicalVolume.current() ?: pending.logical)
            playerDacOwner.activeOwner = owner
            check(current === pending.old)
        }
        sink.detachPlayerRetainedLeg(pending.boundary)
        return PlayerBoundaryResult.RETAINED
    }

    override fun pumpPlayerOutput(output: OpenedOutput, maxWireFrames: Int) {
        val selected = synchronized(lock) { if (current === output) output.selected else null }
        selected?.pumpPlayerPcm(maxWireFrames)
    }

    override fun preparePlayerTransition(sink: PlayerRolloverSink, identity: Any, revision: Long): PlayerTransitionResult =
        when (preparePlayerRollover(sink, identity, revision)) {
            PlayerBoundaryResult.WAIT -> PlayerTransitionResult.WAIT
            PlayerBoundaryResult.RETAINED -> PlayerTransitionResult.RETAINED
            PlayerBoundaryResult.UNAVAILABLE -> PlayerTransitionResult.UNAVAILABLE
        }

    /** Cancel a pending successor; physical ownership is kept until the exact receipt is terminal. */
    internal fun cancelPlayerRollover(finalize: Boolean) {
        synchronized(lock) {
            if (finalize && playerDacOwner.failedClearRetiring) playerDacOwner.failedClearFinalRequested = true
            if (finalize && playerAndroidActive) playerAndroidFinalPending = true
            if (playerDsdOwner != null || playerDsdPending != null) {
                if (finalize) playerDsdFinalRequested = true else if (!playerDsdFinalRequested) playerDsdContinuationRequested = true
            }
        }
        val staged = cancelStagedPlayerReopen(finalize)
        val precommitted = synchronized(lock) { playerDacOwner.precommitted.also { playerDacOwner.precommitted = null; playerDacOwner.precommittedLayout = null } }
        if (precommitted != null) close(precommitted)
        val retained = synchronized(lock) {
            playerDacOwner.cancelReading()
            if (playerDacOwner.retiring != null) {
                playerDacOwner.finalizeAfterRetirement = playerDacOwner.finalizeAfterRetirement || finalize
                if (!finalize) playerDacOwner.allowSuccessorRebind = true
                return
            }
            val leg = playerDacOwner.retained
            if (leg == null) {
                if (!finalize && playerDacOwner.reopen != null) playerDacOwner.allowSuccessorRebind = true
                if (finalize && staged) {
                    playerDacOwner.finalizeAfterRetirement = true
                    playerDacOwner.reopen = null
                } else if (finalize && !playerAndroidFinalPending) {
                    val snapshot = logicalVolume.current()
                    if (snapshot != null && playerDacOwner.reopen != null) logicalVolume.finish(snapshot.generation, snapshot.handBack)
                    playerDacOwner.reopen = null
                }
                return
            }
            playerDacOwner.allowSuccessorRebind = !finalize
            playerDacOwner.finalizeAfterRetirement = finalize
            leg
        }
        startPlayerRetirement(retained, finalize)
    }

    private fun cancelStagedPlayerReopen(finalize: Boolean = false): Boolean {
        val attempt = synchronized(lock) {
            playerDacOwner.reopenAttempt?.also {
                playerDacOwner.reopenAttempt = null
                playerDacOwner.stagedRetirementPending = true
                playerDacOwner.finalizeAfterRetirement = playerDacOwner.finalizeAfterRetirement || finalize
                protectedOpenUnresolved = IllegalStateException("cancelled DAC reopen is retiring")
            }
        } ?: return false
        attempt.future.whenComplete { result, _ ->
            playerDacOwner.receiptScope.launch {
                try {
                    if (result != null) {
                        val selected = result.selected
                        val session = checkNotNull(selected.session)
                        selected.closeForTemporaryAndroidHandBack(session.info)
                        attempt.cleanup.complete(dev.usbdac.PlayerOpenCleanup.Receipt(session.usbHandBack))
                    }
                    val clean = when (val disposition = attempt.cleanup.join()) {
                        dev.usbdac.PlayerOpenCleanup.NoResources -> true
                        is dev.usbdac.PlayerOpenCleanup.Receipt -> {
                            val terminal = disposition.state.first { it is UsbHostHandBack.Released || it is UsbHostHandBack.Detached || it is UsbHostHandBack.Failed }
                            terminal == UsbHostHandBack.Released || terminal is UsbHostHandBack.Detached && terminal.detail == null
                        }
                        is dev.usbdac.PlayerOpenCleanup.Unresolved -> { synchronized(lock) { protectedOpenUnresolved = disposition.cause }; false }
                    }
                    synchronized(lock) {
                        if (clean) {
                            if (playerDacOwner.finalizeAfterRetirement) {
                                logicalVolume.current()?.let { logicalVolume.finish(it.generation, it.handBack) }
                                playerDacOwner.finalizeAfterRetirement = false
                            }
                            protectedOpenUnresolved = null
                            playerDacOwner.stagedRetirementPending = false
                            closeReceiptScopeIfSettled()
                        }
                    }
                } catch (failure: Throwable) { synchronized(lock) { protectedOpenUnresolved = failure } }
            }
        }
        return true
    }

    private fun startPlayerRetirement(retained: PlayerDacSessionOwner.Retained, finalizing: Boolean) {
        val session = checkNotNull(retained.old.selected?.session)
        val future = java.util.concurrent.CompletableFuture<Unit>()
        synchronized(lock) {
            if (playerDacOwner.retiring != null) {
                playerDacOwner.finalizeAfterRetirement = playerDacOwner.finalizeAfterRetirement || finalizing
                return
            }
            check(playerDacOwner.retained === retained)
            playerDacOwner.retiring = PlayerDacSessionOwner.Retiring(retained, future, System.nanoTime() + 5_000_000_000L, finalizing)
        }
        try {
            playerDacOwner.retirementExecutor.execute {
                try {
                    var muteFailure: Throwable? = null
                    if (!finalizing) normalizeTemporaryGain(session)
                    try { normalizeClearTransientMute(session) } catch (failure: Throwable) { muteFailure = failure }
                    if (!finalizing) syncOriginalFenceBeforeHandBack(session)
                    try { if (!finalizing) logicalVolume.beginTemporaryHandBack(session, retained.baseline) }
                    catch (failure: Throwable) { if (muteFailure == null) muteFailure = failure else muteFailure?.addSuppressed(failure) }
                    val receipt = if (finalizing && muteFailure == null) retained.owner.finish(retained.leg) else retained.owner.releaseKeepingLevel(retained.leg)
                    // A suspended observer preserves late evidence without parking the retirement worker.
                    playerDacOwner.receiptScope.launch {
                    try {
                    val terminal = receipt.first { it is UsbHostHandBack.Released || it is UsbHostHandBack.Detached || it is UsbHostHandBack.Failed }
                    if (terminal == UsbHostHandBack.Released || terminal is UsbHostHandBack.Detached && terminal.detail == null) {
                        retained.owner.completeRelease()
                        synchronized(lock) {
                            val end = playerDacOwner.finalizeAfterRetirement || finalizing
                            if (end) logicalVolume.current()?.let { logicalVolume.finish(it.generation, it.handBack) }
                            if (current === retained.old) { current = null; mutableSelected.value = null; (volume as MutableStateFlow).value = null }
                            watching?.cancel(); watching = null; volumeWatching?.cancel(); volumeWatching = null
                            currentMapped = false
                            playerDacOwner.retained = null; playerDacOwner.retiring = null; playerDacOwner.activeOwner = null
                            playerDacOwner.reopen = if (muteFailure == null && !end && terminal == UsbHostHandBack.Released)
                                PlayerDacSessionOwner.ReopenContext(session, retained.successor, retained.boundary.revision) else null
                            if (muteFailure != null) protectedOpenUnresolved = muteFailure
                            playerDacOwner.finalizeAfterRetirement = false
                            closeReceiptScopeIfSettled()
                        }
                        future.complete(Unit)
                    } else future.completeExceptionally(IllegalStateException("DAC retirement failed: $terminal"))
                    } catch (failure: Throwable) { future.completeExceptionally(failure) }
                    }
                } catch (failure: Throwable) { future.completeExceptionally(failure) }
            }
        } catch (failure: Throwable) { future.completeExceptionally(failure); throw failure }
    }

    private fun syncOriginalFenceBeforeHandBack(session: dev.usbdac.DacSession) {
        val prior = logicalVolume.current()?.originalControlFence ?: return
        val volume = session.volume ?: return
        try {
            val fresh = volume.refreshPlayerOriginal(prior).get(5, java.util.concurrent.TimeUnit.SECONDS)
            if (!logicalVolume.recordOriginalFence(session, fresh)) logicalVolume.markOriginalUnavailable()
        } catch (_: Exception) { logicalVolume.markOriginalUnavailable() }
    }

    /** Normalize only a queue-confirmed library gain after the old writer is stopped. */
    private fun normalizeTemporaryGain(session: dev.usbdac.DacSession) {
        val volume = session.volume ?: return
        try {
            val before = synchronized(lock) { logicalVolume.current() } ?: return
            if (!logicalVolume.ownsForHandBack(session) || before.attachmentLost ||
                attachmentGenerations.generation(session.info) != before.attachmentGeneration) {
                logicalVolume.recordGainNormalization(LogicalDacVolumeSession.GainNormalization.LIMITED); return
            }
            val target = logicalVolume.unduckTargetDb(session) ?: return
            val observed = volume.readPlayerBoundary(playerDacOwner.token, playerVolumeIntent.incrementAndGet())
                .get(5, java.util.concurrent.TimeUnit.SECONDS)
            val latest = synchronized(lock) { logicalVolume.current() }
            if (latest == null || latest.generation != before.generation || latest.attachmentGeneration != before.attachmentGeneration ||
                latest.attachmentLost || latest.playerGain != before.playerGain || latest.duck != before.duck ||
                latest.deviceLevel != before.deviceLevel || latest.desiredHardwareDb != before.desiredHardwareDb || latest.muted != before.muted ||
                observed.writeSequenceAtEnqueue != observed.writeSequenceAtReadback || observed.writeSequenceAtReadback != volume.playerWriteSequence()) {
                logicalVolume.recordGainNormalization(LogicalDacVolumeSession.GainNormalization.LIMITED); return
            }
            val owned = observed.lastLevelWrite
            val tolerance = volume.range.resDb.coerceAtLeast(0.01)
            if (owned == null || owned.ownerToken !== playerDacOwner.token || owned.failure != null || owned.state == null ||
                kotlin.math.abs(checkNotNull(owned.state).db - observed.state.db) > tolerance) {
                volume.excludePlayerOriginalControls(level = true, mute = false)
                logicalVolume.observePlayerBoundary(session, observed.state, externalLevel = true, externalMute = false)
                logicalVolume.recordGainNormalization(LogicalDacVolumeSession.GainNormalization.EXTERNAL_CHANGE)
                return
            }
            val applied = volume.applyPlayerBoundary(playerDacOwner.token, playerVolumeIntent.incrementAndGet(),
                observed.writeSequenceAtReadback, observed.state, target, null).get(5, java.util.concurrent.TimeUnit.SECONDS)
            if (applied.writeSequenceAtReadback != volume.playerWriteSequence() || kotlin.math.abs(applied.state.db - target) > tolerance)
                throw DacException(DacErrorCode.VOLUME_UNAVAILABLE, "hardware gain normalization not confirmed")
            if (!logicalVolume.confirmNormalizedGain(session, before, applied.state, target)) return
        } catch (_: Throwable) {
            logicalVolume.recordGainNormalization(LogicalDacVolumeSession.GainNormalization.LIMITED)
        }
    }

    /** Only after drain or exact stream termination, clear an app-owned transient hardware mute. */
    private fun normalizeClearTransientMute(session: dev.usbdac.DacSession) {
        val volume = session.volume ?: return
        val owned = synchronized(lock) { clearTransientMuteSession === session && logicalVolume.ownsForHandBack(session) }
        if (!owned) return
        val boundary = volume.readPlayerBoundary(playerDacOwner.token, playerVolumeIntent.incrementAndGet())
            .get(5, java.util.concurrent.TimeUnit.SECONDS)
        val intent = synchronized(lock) { logicalVolume.current() }
            ?: throw DacException(DacErrorCode.VOLUME_UNAVAILABLE, "DAC mute ownership unavailable")
        if (intent.muted) { synchronized(lock) { clearTransientMuteSession = null }; return }
        if (boundary.state.muted == null) throw DacException(DacErrorCode.VOLUME_UNAVAILABLE, "DAC mute readback unavailable")
        if (boundary.lastMuteWrite?.ownerToken !== playerDacOwner.token || boundary.lastMuteWrite?.state?.muted != true) {
            volume.excludePlayerOriginalControls(level = false, mute = true)
            logicalVolume.observePlayerBoundary(session, boundary.state, externalLevel = false, externalMute = true)
            synchronized(lock) { clearTransientMuteSession = null }
            return
        }
        if (boundary.state.muted == true) {
            val applied = volume.applyPlayerBoundary(playerDacOwner.token, playerVolumeIntent.incrementAndGet(),
                boundary.writeSequenceAtReadback, boundary.state, boundary.state.db, false).get(5, java.util.concurrent.TimeUnit.SECONDS)
            check(applied.state.muted == false && applied.writeSequenceAtReadback == volume.playerWriteSequence())
        }
        synchronized(lock) { if (clearTransientMuteSession === session) clearTransientMuteSession = null }
    }

    internal fun disposePlayerRollover() {
        cancelPlayerRollover(finalize = true)
        synchronized(lock) {
            playerDacOwner.disposed = true
            playerDacOwner.pendingControls.toList().forEach { it.complete(PlayerDeviceControlResult.Unavailable(null, "Player is released")) }
            playerDacOwner.retirementExecutor.shutdown()
            closeReceiptScopeIfSettled()
        }
    }

    private fun refreshRetainedFence(retained: PlayerDacSessionOwner.Retained): Boolean {
        val selected = checkNotNull(retained.old.selected)
        val volume = checkNotNull(selected.volume)
        val session = checkNotNull(selected.session)
        val pending = synchronized(lock) { playerDacOwner.refence }
        if (pending == null) {
            if (retained.refenceAttempts != 0) throw DacException(DacErrorCode.VOLUME_UNAVAILABLE, "DAC intent changed after its retry")
            val snapshot = logicalVolume.current() ?: throw DacException(DacErrorCode.VOLUME_UNAVAILABLE, "DAC intent unavailable")
            val future = volume.readPlayerBoundary(playerDacOwner.token, retained.boundary.revision)
            synchronized(lock) {
                check(playerDacOwner.retained === retained && playerDacOwner.refence == null)
                playerDacOwner.refence = PlayerDacSessionOwner.Reading(retained.old, retained.boundary, retained.successor,
                    snapshot, future, System.nanoTime() + 5_000_000_000L, 1)
            }
            return false
        }
        if (!pending.future.isDone) {
            if (System.nanoTime() >= pending.deadlineNs) throw DacException(DacErrorCode.VOLUME_UNAVAILABLE, "DAC intent readback timed out")
            return false
        }
        val observed = try { pending.future.getNow(null) } catch (_: Exception) { null }
        val now = logicalVolume.current()
        if (observed == null || now == null || now.generation != pending.logical.generation ||
            now.playerGain != pending.logical.playerGain || now.deviceLevel != pending.logical.deviceLevel ||
            now.duck != pending.logical.duck || now.muted != pending.logical.muted ||
            observed.writeSequenceAtEnqueue != observed.writeSequenceAtReadback ||
            observed.writeSequenceAtReadback != volume.playerWriteSequence() ||
            observed.lastLevelWrite?.failure != null || observed.lastMuteWrite?.failure != null)
            throw DacException(DacErrorCode.VOLUME_UNAVAILABLE, "DAC intent changed during readback")
        val lastLevel = observed.lastLevelWrite?.state
        val externalLevel = observed.lastLevelWrite?.ownerToken !== playerDacOwner.token || lastLevel == null ||
            kotlin.math.abs(lastLevel.db - observed.state.db) > volume.range.resDb.coerceAtLeast(0.01)
        val externalMute = observed.lastMuteWrite?.ownerToken !== playerDacOwner.token || observed.lastMuteWrite?.state?.muted != observed.state.muted
        volume.excludePlayerOriginalControls(externalLevel, externalMute)
        logicalVolume.observePlayerBoundary(session, observed.state, externalLevel, externalMute)
        synchronized(lock) {
            check(playerDacOwner.retained === retained && playerDacOwner.refence === pending)
            val latest = checkNotNull(logicalVolume.current())
            val baseline = if (externalLevel || externalMute) retained.baseline.copy(
                deviceLevel = if (externalLevel) latest.deviceLevel else retained.baseline.deviceLevel,
                desiredHardwareDb = if (externalLevel) latest.desiredHardwareDb else retained.baseline.desiredHardwareDb,
                muted = if (externalMute) latest.muted else retained.baseline.muted) else retained.baseline
            playerDacOwner.retained = retained.copy(volumeSequence = observed.writeSequenceAtReadback,
                logical = latest, refenceAttempts = 1, baseline = baseline)
            playerDacOwner.refence = null
        }
        return true
    }

    override fun playerOutputReady(request: StreamRequest, layout: PcmLayoutRequest?, identity: Any?, revision: Long): Boolean {
        synchronized(lock) {
            playerDacOwner.retiring?.let { retiring ->
                if (retiring.future.isCompletedExceptionally) {
                    try { retiring.future.join() } catch (failure: Exception) {
                        throw DacException(DacErrorCode.INVALID_STATE, "DAC retirement failed", failure)
                    }
                }
                if (System.nanoTime() >= retiring.deadlineNs)
                    throw DacException(DacErrorCode.INVALID_STATE, "DAC cancellation retirement remains unresolved")
                return false
            }
            if (playerDacOwner.allowSuccessorRebind && playerDacOwner.reopen != null && identity != null) {
                val old = checkNotNull(playerDacOwner.reopen)
                playerDacOwner.reopen = old.copy(successor = identity, revision = revision)
                playerDacOwner.allowSuccessorRebind = false
            }
        }
        val retained = synchronized(lock) { playerDacOwner.retained } ?: run {
            val reopen = synchronized(lock) { playerDacOwner.reopen } ?: return synchronized(lock) { playerDacOwner.retiring == null }
            check(identity === reopen.successor && revision == reopen.revision) { "DAC rollover successor changed" }
            return stagePlayerReopen(reopen, request, layout)
        }
        val selected = checkNotNull(retained.old.selected)
        check(identity === retained.successor && revision == retained.boundary.revision) { "DAC rollover successor changed" }
        val volume = checkNotNull(selected.volume)
        val session = checkNotNull(selected.session)
        synchronized(lock) {
            val snapshot = logicalVolume.current()
            if (current !== retained.old || pendingPolicy != null || loss.blocksOpen() || snapshot?.generation != retained.logical.generation ||
                selectors.value.directUsbAttachmentAdmission(session.info) != OutputSelector.DirectUsbAdmission.PERMITTED_CANDIDATE)
                throw DacException(DacErrorCode.VOLUME_UNAVAILABLE, "DAC rollover authority changed before successor")
        }
        if (volume.playerWriteSequence() != retained.volumeSequence || synchronized(lock) { playerDacOwner.refence != null }) {
            refreshRetainedFence(retained)
            return false
        }
        val currentIntent = logicalVolume.current()
        val intentChanged = currentIntent == null || currentIntent.playerGain != retained.baseline.playerGain ||
            currentIntent.duck != retained.baseline.duck || currentIntent.muted != retained.baseline.muted ||
            currentIntent.deviceLevel != retained.baseline.deviceLevel || currentIntent.desiredHardwareDb != retained.baseline.desiredHardwareDb
        if (!intentChanged && layout == null && retained.old.request == request && selected.canPlayerReusePlain()) return true
        if (!intentChanged && layout == null && retained.old.request.channels == request.channels && selected.canPlayerReusePlain()) {
            when (val result = retained.owner.reconfigurePlainPcm(retained.leg, request, listOf(request))) {
                dev.usbdac.PlayerPcmReconfiguration.NeedsPhysicalReopen -> Unit
                is dev.usbdac.PlayerPcmReconfiguration.Replaced -> {
                    val opened = synchronized(lock) {
                        check(playerDacOwner.retained === retained && current === retained.old)
                        watching?.cancel(); volumeWatching?.cancel()
                        playerDacOwner.retained = null
                        adopt(result.output, if (result.rollbackCause == null) request else retained.old.request, applyVolume = false)
                            .also { playerDacOwner.precommitted = it }
                    }
                    if (result.rollbackCause != null || !result.successorFormatAccepted || volume.playerWriteSequence() != retained.volumeSequence)
                        throw DacException(DacErrorCode.VOLUME_UNAVAILABLE, "DAC reconfiguration could not commit the successor", result.rollbackCause)
                    check(opened.request == request)
                    return true
                }
            }
        }
        val retiring = synchronized(lock) { playerDacOwner.retiring }
        if (retiring == null) {
            startPlayerRetirement(retained, finalizing = false)
            return false
        }
        if (retiring.future.isCompletedExceptionally) {
            try { retiring.future.join() } catch (failure: Exception) {
                throw DacException(DacErrorCode.INVALID_STATE, "DAC rollover retirement failed", failure)
            }
        }
        if (System.nanoTime() >= retiring.deadlineNs)
            throw DacException(DacErrorCode.INVALID_STATE, "DAC rollover retirement remains unresolved")
        return false
    }

    internal fun playerPhysicalHandoffReady(identity: Any, revision: Long): Boolean {
        val retained = synchronized(lock) {
            requireRetiredMapping()
            playerAndroidFences.forEach { pending ->
                if (pending.fence.status() == ObservedAndroidAudioOutputProvider.PlayerFenceState.UNRESOLVED)
                    throw DacException(DacErrorCode.INVALID_STATE, "Android output retirement proof unavailable")
                if (pending.fence.status() != ObservedAndroidAudioOutputProvider.PlayerFenceState.RELEASED) {
                    if (System.nanoTime() >= pending.deadline) throw DacException(DacErrorCode.INVALID_STATE, "Android output retirement remains unresolved")
                    return false
                }
            }
            if (playerAndroidFences.isNotEmpty()) {
                playerAndroidFences.clear()
                playerAndroidActive = false
                if (playerAndroidFinalPending) {
                    logicalVolume.current()?.let { logicalVolume.finish(it.generation, it.handBack) }
                    playerDacOwner.reopen = null; playerAndroidFinalPending = false
                    throw DacException(DacErrorCode.INVALID_STATE, "Player stopped during Android output retirement")
                }
            }
            playerDacOwner.retiring?.let { pending ->
                if (pending.future.isCompletedExceptionally) {
                    try { pending.future.join() } catch (failure: Exception) {
                        throw DacException(DacErrorCode.INVALID_STATE, "DAC retirement failed", failure)
                    }
                }
                if (System.nanoTime() >= pending.deadlineNs) throw DacException(DacErrorCode.INVALID_STATE, "DAC retirement remains unresolved")
                return false
            }
            playerDacOwner.reopen?.let { reopen ->
                if (playerDacOwner.allowSuccessorRebind) {
                    playerDacOwner.reopen = reopen.copy(successor = identity, revision = revision)
                    playerDacOwner.allowSuccessorRebind = false
                } else check(reopen.successor === identity && reopen.revision == revision)
                return true
            }
            playerDacOwner.retained
        } ?: return true
        check(retained.successor === identity && retained.boundary.revision == revision)
        val volume = retained.old.selected?.volume
        if (volume != null && (volume.playerWriteSequence() != retained.volumeSequence || synchronized(lock) { playerDacOwner.refence != null })) {
            refreshRetainedFence(retained)
            return false
        }
        startPlayerRetirement(retained, finalizing = false)
        return false
    }

    private fun stagePlayerReopen(retained: PlayerDacSessionOwner.ReopenContext, request: StreamRequest, layout: PcmLayoutRequest?): Boolean {
        val attempt = synchronized(lock) { playerDacOwner.reopenAttempt }
        if (attempt == null) {
            val oldSession = retained.session
            val policy = synchronized(lock) {
                requireRetiredMapping()
                check(playerDacOwner.reopen === retained && current == null && pendingPolicy == null && !loss.blocksOpen())
                checkNotNull(logicalVolume.reopenPolicy(oldSession.info, activePolicy, attachmentGenerations.generation(oldSession.info)))
            }
            val future = java.util.concurrent.CompletableFuture<PlayerDacSessionOwner.Reopened>()
            val created = PlayerDacSessionOwner.ReopenAttempt(retained, request, layout, future, System.nanoTime() + 5_000_000_000L)
            synchronized(lock) { check(playerDacOwner.reopenAttempt == null); playerDacOwner.reopenAttempt = created }
            playerDacOwner.receiptScope.launch {
                kotlinx.coroutines.delay(5_000)
                if (synchronized(lock) { playerDacOwner.reopenAttempt === created }) cancelStagedPlayerReopen()
            }
            try {
                playerDacOwner.retirementExecutor.execute {
                    var selected: SelectedOutput? = null
                    var physicalOpenStarted = false
                    try {
                        val selector = selectorFactory(context, policy)
                        physicalOpenStarted = true
                        val prepared = selector.preparePlayerUsb(oldSession.info, originalOpenScope)
                        val pair = try {
                            if (layout == null) selector.openPlayer(request, playerDacOwner.token, originalOpenScope) to null else {
                                val constraint = dev.usbdac.PcmChannelConstraint(layout.layout.orderedChannels.map { it.position })
                                val numeric = layout.numeric
                                if (numeric != null) selector.openPlayerPcmLayout(request, constraint, playerDacOwner.token, numeric.sdkSourceLayout,
                                    numeric.validBits, numeric.occurrence.descriptorRevision, widen = true, originalScope = originalOpenScope)
                                else selector.openPlayerPcmLayout(request, constraint, playerDacOwner.token, originalScope = originalOpenScope)
                            }
                        } catch (failure: Throwable) {
                            try { prepared.close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
                            throw failure
                        }
                        val output = pair.first
                        selected = output
                        val newSession = checkNotNull(output.session)
                        check(output.kind == dev.usbdac.OutputKind.DIRECT_USB && samePlayerAttachment(oldSession.info, newSession.info))
                        val volume = checkNotNull(output.volume)
                        val readback = volume.readPlayerBoundary(playerDacOwner.token, retained.revision)
                        val result = PlayerDacSessionOwner.Reopened(selector, output, pair.second, readback)
                        val valid = synchronized(lock) {
                            if (playerDacOwner.reopenAttempt === created && !playerDacOwner.disposed) {
                                future.complete(result); true
                            } else false
                        }
                        if (!valid) {
                            output.closeForTemporaryAndroidHandBack(oldSession.info)
                            created.cleanup.complete(dev.usbdac.PlayerOpenCleanup.Receipt(newSession.usbHandBack))
                            future.completeExceptionally(IllegalStateException("DAC reopen was cancelled"))
                        }
                    } catch (failure: Throwable) {
                        selected?.let { output -> try {
                            if (output.session != null) output.closeForTemporaryAndroidHandBack(oldSession.info) else output.close()
                            output.session?.let { created.cleanup.complete(dev.usbdac.PlayerOpenCleanup.Receipt(it.usbHandBack)) }
                        } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) } }
                        if (!created.cleanup.isDone) created.cleanup.complete(if (!physicalOpenStarted)
                            dev.usbdac.PlayerOpenCleanup.NoResources else dev.usbdac.playerOpenCleanup(failure, oldSession.info))
                        future.completeExceptionally(failure)
                    }
                }
            } catch (failure: Throwable) { created.cleanup.complete(dev.usbdac.PlayerOpenCleanup.NoResources); future.completeExceptionally(failure) }
            return false
        }
        check(attempt.retained === retained && attempt.request == request && attempt.layout == layout)
        if (!attempt.future.isDone) {
            if (System.nanoTime() >= attempt.deadlineNs) { cancelStagedPlayerReopen(); throw DacException(DacErrorCode.INVALID_STATE, "DAC reopen timed out") }
            return false
        }
        val opened = try { attempt.future.join() } catch (failure: Exception) {
            cancelStagedPlayerReopen()
            throw DacException(DacErrorCode.INVALID_STATE, "DAC reopen failed", failure)
        }
        if (!opened.readback.isDone) {
            if (System.nanoTime() >= attempt.deadlineNs) { cancelStagedPlayerReopen(); throw DacException(DacErrorCode.VOLUME_UNAVAILABLE, "DAC reopen readback timed out") }
            return false
        }
        val readback = try { opened.readback.join() } catch (failure: Exception) {
            cancelStagedPlayerReopen()
            throw DacException(DacErrorCode.VOLUME_UNAVAILABLE, "DAC reopen readback failed", failure)
        }
        val volume = checkNotNull(opened.selected.volume)
        if (readback.writeSequenceAtEnqueue != readback.writeSequenceAtReadback ||
            (attempt.intentApply == null && readback.writeSequenceAtReadback != volume.playerWriteSequence()) || !readback.state.db.isFinite()) {
            cancelStagedPlayerReopen()
            throw DacException(DacErrorCode.VOLUME_UNAVAILABLE, "DAC reopen intent changed before confirmation")
        }
        val newSession = checkNotNull(opened.selected.session)
        if (logicalVolume.fallbackIntentChanged() || attempt.intentApply != null) {
            val applying = attempt.intentApply
            if (applying == null) {
                val intent = checkNotNull(logicalVolume.current())
                val target = logicalVolume.reopenTargetDb(newSession)
                    ?: throw DacException(DacErrorCode.VOLUME_UNAVAILABLE, "DAC reopen intent has no safe target")
                val muted = intent.muted || intent.playerGain * intent.duck == 0f
                if (muted && !volume.hasMute) throw DacException(DacErrorCode.VOLUME_UNAVAILABLE, "DAC mute cannot be confirmed")
                attempt.appliedIntent = intent
                attempt.intentApply = volume.applyPlayerBoundary(playerDacOwner.token, playerVolumeIntent.incrementAndGet(),
                    readback.writeSequenceAtReadback, readback.state, target, muted.takeIf { volume.hasMute })
                return false
            }
            if (!applying.isDone) {
                if (System.nanoTime() >= attempt.deadlineNs) { cancelStagedPlayerReopen(); throw DacException(DacErrorCode.VOLUME_UNAVAILABLE, "DAC intent application timed out") }
                return false
            }
            val applied = try { applying.join() } catch (failure: Exception) {
                cancelStagedPlayerReopen(); throw DacException(DacErrorCode.VOLUME_UNAVAILABLE, "DAC intent application failed", failure)
            }
            val intent = logicalVolume.current()
            val expected = attempt.appliedIntent
            if (intent == null || expected == null || intent.generation != expected.generation || intent.deviceLevel != expected.deviceLevel ||
                intent.playerGain != expected.playerGain || intent.duck != expected.duck || intent.muted != expected.muted ||
                applied.writeSequenceAtReadback != volume.playerWriteSequence()) {
                cancelStagedPlayerReopen(); throw DacException(DacErrorCode.VOLUME_UNAVAILABLE, "DAC intent changed during confirmation")
            }
            logicalVolume.observeAppliedReopen(newSession, applied.state)
            synchronized(lock) { clearTransientMuteSession = if (expected.playerGain * expected.duck == 0f && !expected.muted && applied.state.muted == true) newSession else null }
        } else logicalVolume.observeUnchangedReopen(newSession)
        synchronized(lock) {
            check(playerDacOwner.reopenAttempt === attempt && playerDacOwner.reopen === retained && current == null && pendingPolicy == null)
            selectors.value = opened.selector; currentMapped = layout != null
            val adopted = adopt(opened.selected, request, applyVolume = false)
            playerDacOwner.precommitted = adopted
            if (layout != null) {
                val receipt = checkNotNull(opened.receipt)
                playerDacOwner.precommittedLayout = LayoutOpenedOutput(adopted,
                    PcmLayoutDescriptor(receipt.wireChannels, PcmLayoutEvidence.USB_CONSTRAINED_RECEIPT, layout.layout.descriptorRevision),
                    receipt.wireToSource, receipt)
            }
            playerDacOwner.reopen = null; playerDacOwner.reopenAttempt = null
        }
        return true
    }

    override fun open(request: StreamRequest): OpenedOutput {
        synchronized(lock) {
            playerDacOwner.precommitted?.let { opened ->
                check(opened === current && opened.request == request)
                playerDacOwner.precommitted = null
                return opened
            }
        }
        val retained = synchronized(lock) { playerDacOwner.retained }
        if (retained != null) {
            val selected = checkNotNull(retained.old.selected)
            check(request == retained.old.request && selected.canPlayerReusePlain())
            val volume = checkNotNull(selected.volume)
            synchronized(lock) {
                check(current === retained.old && pendingPolicy == null && !loss.blocksOpen() &&
                    playerDacOwner.retained === retained && volume.playerWriteSequence() == retained.volumeSequence &&
                    logicalVolume.current()?.generation == retained.logical.generation)
            }
            val replacement = retained.owner.commitExactReuse(retained.leg, selected.format)
            return synchronized(lock) {
                check(playerDacOwner.retained === retained && current === retained.old)
                watching?.cancel(); volumeWatching?.cancel()
                playerDacOwner.retained = null
                adopt(replacement, request, applyVolume = false)
            }
        }
        synchronized(lock) { check(playerDacOwner.reopen == null && playerDacOwner.reopenAttempt == null) { "DAC reopen is not confirmed" } }
        return synchronized(lock) {
        requireRetiredMapping()
        if (request.channels > 2) throw DacException(DacErrorCode.UNSUPPORTED, "named layout requires an explicitly selected constrained output")
        check(current == null) { "close the output in use before opening another" }
        applyPendingAtBoundary()
        if (loss.blocksOpen()) throw DacException(DacErrorCode.DEVICE_LOST, "Output lost; explicit policy reselection required")
        lookAgain = false
        adopt(selectors.value.openPlayer(request, playerDacOwner.token, originalOpenScope), request)
        }
    }

    override fun layoutSupport(request: PcmLayoutRequest): PcmLayoutSupport = synchronized(lock) {
        val r = request.request
        if (r.channels !in 1..8) PcmLayoutSupport.UNSUPPORTED else when (if (request.numeric != null) supportSnapshot.namedSupportWithWidening(r) else supportSnapshot.namedSupport(r)) {
            OutputSelector.PcmSupport.DIRECT -> PcmLayoutSupport.EXACT_PENDING_NEGOTIATION
            OutputSelector.PcmSupport.UNKNOWN -> PcmLayoutSupport.EXACT_PENDING_NEGOTIATION
            else -> PcmLayoutSupport.UNSUPPORTED
        }
    }

    override fun layoutSupportWithWidening(request: PcmLayoutRequest): PcmLayoutSupport = synchronized(lock) {
        val r = request.request
        if (r.channels !in 1..8) PcmLayoutSupport.UNSUPPORTED else when (supportSnapshot.namedSupportWithWidening(r)) {
            OutputSelector.PcmSupport.DIRECT, OutputSelector.PcmSupport.UNKNOWN -> PcmLayoutSupport.EXACT_PENDING_NEGOTIATION
            else -> PcmLayoutSupport.UNSUPPORTED
        }
    }

    override fun layoutSupportAtBoundary(request: PcmLayoutRequest, allowWidening: Boolean): PcmLayoutSupport = synchronized(lock) {
        val format = request.request
        if (format.channels !in 1..8) return@synchronized PcmLayoutSupport.UNSUPPORTED
        val pending = pendingPolicy
        val snapshot = if (pending == null) supportSnapshot else preparePending(pending).second
        val support = if (allowWidening) snapshot.namedSupportWithWidening(format) else snapshot.namedSupport(format)
        when (support) {
            OutputSelector.PcmSupport.DIRECT, OutputSelector.PcmSupport.UNKNOWN -> PcmLayoutSupport.EXACT_PENDING_NEGOTIATION
            else -> PcmLayoutSupport.UNSUPPORTED
        }
    }

    override fun openLayout(request: PcmLayoutRequest): LayoutOpenedOutput {
        synchronized(lock) {
            playerDacOwner.precommittedLayout?.let { opened ->
                check(opened.output === current && opened.output.request == request.request)
                playerDacOwner.precommittedLayout = null; playerDacOwner.precommitted = null
                return opened
            }
            check(playerDacOwner.reopen == null && playerDacOwner.reopenAttempt == null) { "DAC reopen is not confirmed" }
        }
        return synchronized(lock) {
        requireRetiredMapping()
        check(current == null) { "close the output in use before opening another" }
        applyPendingAtBoundary()
        if (loss.blocksOpen()) throw DacException(DacErrorCode.DEVICE_LOST, "Output lost; explicit policy reselection required")
        val constraint = dev.usbdac.PcmChannelConstraint(request.layout.orderedChannels.map { it.position })
        val selector = selectors.value
        val (selected, receipt) = try {
            val numeric = request.numeric
            if (numeric != null) selector.openPlayerPcmLayout(request.request, constraint, playerDacOwner.token, numeric.sdkSourceLayout,
                numeric.validBits, numeric.occurrence.descriptorRevision, widen = true, originalScope = originalOpenScope)
            else selector.openPlayerPcmLayout(request.request, constraint, playerDacOwner.token, originalScope = originalOpenScope)
        }
            catch (error: dev.usbdac.OutputRetirementException) {
                mappedRetirementFailure = error
                throw LayoutOpenException("Selected output retirement failed", true, error)
            }
        currentMapped = true
        try {
            val opened = adopt(selected, request.request)
            LayoutOpenedOutput(opened, PcmLayoutDescriptor(receipt.wireChannels, if (selected.session != null) PcmLayoutEvidence.USB_CONSTRAINED_RECEIPT else PcmLayoutEvidence.SUPPLIED_OUTPUT, request.layout.descriptorRevision), receipt.wireToSource, receipt)
        } catch (error: Throwable) {
            try {
                val adopted = current
                if (adopted != null) close(adopted) else { selected.close(); currentMapped = false }
            } catch (cleanup: Throwable) {
                error.addSuppressed(cleanup); mappedRetirementFailure = cleanup
                throw LayoutOpenException("Selected output cleanup failed", true, error)
            }
            throw error
        }
    }
    }

    private fun adopt(selected: SelectedOutput, request: StreamRequest, applyVolume: Boolean = true,
        ownerSelector: OutputSelector = selectors.value): OpenedOutput {
        try { pcmProfile?.let { selected.installPlayerPcmProfile(playerDacOwner.token, it) } }
        catch (failure: Throwable) {
            try { selected.close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            throw failure
        }
        if (selected.session != null && selected.isReservedForPlayer(playerDacOwner.token) && playerDacOwner.activeOwner == null) {
            playerDacOwner.activeOwner = ownerSelector.adoptPlayerOutput(selected, playerDacOwner.token)
        }
        committedOutputGeneration = Math.addExact(committedOutputGeneration, 1L)
        lookAgain = false
        supportSnapshot = selectors.value.pcmSupportSnapshot()
        val opened = OpenedOutput(selected, selected.format, request, selected)
        current = opened
        mutableSelected.value = selected
        (volume as MutableStateFlow).value = selected.volume
        mutableNotice.value = null
        selected.session?.let { session ->
            val generation = attachmentGenerations.generation(session.info)
            logicalVolume.bindDirect(session, multiplier, selected.volume?.state?.value?.muted == true, 1f, generation)
            val volumeControl = selected.volume
            val owner = originalControlOwner
            if (volumeControl != null && owner != null) {
                try {
                    val prior = logicalVolume.current()?.originalControlFence
                    val fence = if (prior == null) volumeControl.capturePlayerOriginal(owner, generation, playerDacOwner.token).get(5, java.util.concurrent.TimeUnit.SECONDS)
                        else volumeControl.refreshPlayerOriginal(prior).get(5, java.util.concurrent.TimeUnit.SECONDS)
                    if (!logicalVolume.recordOriginalFence(session, fence)) logicalVolume.markOriginalUnavailable()
                } catch (_: Exception) { logicalVolume.markOriginalUnavailable() }
            } else logicalVolume.markOriginalUnavailable()
            volumeWatching?.cancel()
            volumeWatching = selected.volume?.state?.onEach { state ->
                synchronized(lock) {
                    if (current === opened) {
                        val base = logicalVolume.current()?.desiredHardwareDb
                        val expected = base?.let { if (multiplier > 0f) it + 20 * log10(multiplier.toDouble()) else null }
                        val confirmed = expected != null && kotlin.math.abs(state.db - expected) <= (selected.volume?.range?.resDb ?: 0.0).coerceAtLeast(0.01)
                        logicalVolume.observedHardware(session, state, if (confirmed) multiplier else null, base)
                    }
                }
            }?.launchIn(scope)
        }
        val resumedDeferredOriginal = logicalVolume.consumeDeferredResume()
        if (resumedDeferredOriginal) {
            // A fresh external readback is not an instruction to overwrite device controls.
            levelBeforeDucking = null
            if (multiplier < 1f) onAttenuationUnavailable?.invoke()
        } else if (applyVolume) {
            val intent = logicalVolume.current()
            if (selected.session != null && selected.volume?.hasMute == true && intent != null && intent.playerGain * intent.duck != 1f)
                beginClearGain(opened, intent)
            else applyMultiplier(selected.volume)
        }
        watching = selected.session?.events
            ?.onEach { event ->
                when (event) {
                    is DacEvent.DeviceLost -> {
                        selected.session?.let { attachmentGenerations.markGone(it.info) }
                        synchronized(lock) {
                            if (loss.markLost(current, opened)) {
                                opened.failure = DacException(DacErrorCode.DEVICE_LOST, "the DAC was unplugged")
                                onDeviceLost?.invoke(opened)
                            }
                        }
                    }
                    is DacEvent.StreamFailed -> opened.failure = event.error
                    else -> Unit
                }
                mutableEvents.tryEmit(event)
            }
            ?.launchIn(scope)
        return opened
    }

    override fun canRecover(error: DacException): Boolean = false

    internal fun isCurrent(output: OpenedOutput): Boolean = synchronized(lock) { loss.isLossOf(output) }
    /** Exact protected output identity used by the paired sink's loss handler. */
    internal fun isProtectedOpened(output: OpenedOutput): Boolean = synchronized(lock) {
        current === output && protectedOpened === output
    }
    /** Retaining a stream requires the original live session and an unchanged direct policy. */
    internal fun isProtectedRetainedOutputEligible(expected: OpenedOutput): Boolean = synchronized(lock) {
        val selected = expected.selected
        val attachment = selected?.session?.info
        current === expected && protectedOpened === expected && selected != null &&
            selected.kind == dev.usbdac.OutputKind.DIRECT_USB && selected.stream != null &&
            selected.session?.state?.value == dev.usbdac.DacState.STREAMING &&
            selected.session?.usbHandBack?.value == UsbHostHandBack.Open &&
            protectedOpenPending == null && protectedOpenUnresolved == null && pendingPolicy == null &&
            activePolicy.allowDirectUsb && (activePolicy.force == null || activePolicy.force == dev.usbdac.OutputKind.DIRECT_USB) &&
            !loss.blocksOpen() && attachment != null && runCatching {
                selectors.value.directUsbAttachmentAdmission(attachment) == OutputSelector.DirectUsbAdmission.PERMITTED_CANDIDATE
            }.getOrDefault(false)
    }
    private var protectedRetirementOwner: ProtectedUsbRetirementOwner? = null
    internal fun bindProtectedRetirement(owner: ProtectedUsbRetirementOwner) { check(protectedRetirementOwner == null); protectedRetirementOwner = owner }

    /** One exact direct-only attempt for the platform DRM PCM route. */
    internal fun openProtectedPcm(request: StreamRequest, constraint: dev.usbdac.PcmChannelConstraint,
        configured: ConfiguredProtectedPcmPolicy? = null): ProtectedPcmOpenOutcome {
        val owner = protectedRetirementOwner
        val ticket = owner?.begin()
        val result = try { openProtectedPcmAttempt(request, constraint, configured) }
        catch (failure: Throwable) { if (ticket != null) owner?.unknown(ticket); throw failure }
        if (ticket != null) when (result) {
            is ProtectedPcmOpenOutcome.CleanRefusal -> owner?.clean(ticket)
            is ProtectedPcmOpenOutcome.Unresolved -> owner?.unknown(ticket)
            is ProtectedPcmOpenOutcome.Retiring -> owner?.watch(ticket, result.handBack)
            is ProtectedPcmOpenOutcome.Opened -> {
                val receipt = result.output.selected?.session?.usbHandBack
                if (receipt == null) owner?.unknown(ticket) else owner?.watch(ticket, receipt)
            }
        }
        return result
    }
    private fun openProtectedPcmAttempt(request: StreamRequest, constraint: dev.usbdac.PcmChannelConstraint,
        configured: ConfiguredProtectedPcmPolicy?): ProtectedPcmOpenOutcome = synchronized(lock) {
        protectedOpenUnresolved?.let { return ProtectedPcmOpenOutcome.Unresolved(it) }
        protectedOpenPending?.let { receipt ->
            when (val state = receipt.value) {
                UsbHostHandBack.Released -> protectedOpenPending = null
                is UsbHostHandBack.Detached -> if (state.detail == null) protectedOpenPending = null
                    else return ProtectedPcmOpenOutcome.Retiring(IllegalStateException("USB cleanup failed"), receipt)
                else -> return ProtectedPcmOpenOutcome.Retiring(IllegalStateException("Prior USB open is still retiring"), receipt)
            }
        }
        try { requireRetiredMapping() } catch (failure: Exception) { return ProtectedPcmOpenOutcome.Unresolved(failure) }
        if (request.channels !in 1..(if (configured != null) 8 else 2)) return ProtectedPcmOpenOutcome.CleanRefusal(DacException(DacErrorCode.UNSUPPORTED, "protected PCM requires a supported direct layout"))
        if (current != null) return ProtectedPcmOpenOutcome.Unresolved(IllegalStateException("A prior output is still owned"))
        try { applyPendingAtBoundary() } catch (failure: Exception) { return ProtectedPcmOpenOutcome.Unresolved(failure) }
        if (loss.blocksOpen()) return ProtectedPcmOpenOutcome.Unresolved(DacException(DacErrorCode.DEVICE_LOST, "Output lost; explicit policy reselection required"))
        lookAgain = false
        val attachment = logicalVolume.current()?.takeUnless { it.attachmentLost }?.attachment
        val retainedPolicy = attachment?.let { logicalVolume.reopenPolicy(it, activePolicy, attachmentGenerations.generation(it)) }
        if (attachment != null && retainedPolicy == null) {
            val failure = DacException(DacErrorCode.INVALID_STATE, "Prior logical DAC hand-back is not complete")
            val receipt = logicalVolume.temporaryHandBack()
            return if (receipt != null) ProtectedPcmOpenOutcome.Retiring(failure, receipt) else ProtectedPcmOpenOutcome.Unresolved(failure)
        }
        val selector = try { protectedDirectSelector(retainedPolicy ?: activePolicy, configured) }
            catch (failure: Exception) { return ProtectedPcmOpenOutcome.CleanRefusal(failure) }
        val result = if (configured != null) selector.openConfiguredProtectedPcmOnce(request, constraint, attachment, configured.allowWidening, originalOpenScope, playerDacOwner.token)
            else selector.openPlayerProtectedPcmOnce(request, constraint, attachment, originalOpenScope, playerDacOwner.token)
        val selected = when (result) {
            is ProtectedUsbOpenResult.Opened -> result.output
            is ProtectedUsbOpenResult.CleanRefusal -> return ProtectedPcmOpenOutcome.CleanRefusal(result.cause)
            is ProtectedUsbOpenResult.Retiring -> {
                protectedOpenPending = result.handBack
                return ProtectedPcmOpenOutcome.Retiring(result.cause, result.handBack)
            }
            is ProtectedUsbOpenResult.Unresolved -> {
                protectedOpenUnresolved = result.cause
                return ProtectedPcmOpenOutcome.Unresolved(result.cause)
            }
        }
        try {
        if (retainedPolicy != null && attachment != null && logicalVolume.fallbackIntentChanged()) {
                val state = checkNotNull(logicalVolume.current())
                val volume = selected.volume
                val effective = (state.playerGain * state.duck).coerceIn(0f, 1f)
                if (volume != null) {
                    val target = logicalVolume.reopenTargetDb(checkNotNull(selected.session))
                        ?: throw DacException(DacErrorCode.VOLUME_UNAVAILABLE, "DAC level hand-back lacks a readback")
                    val muted = state.muted || effective == 0f
                    val observed = volume.applyInitialHandoff(target, muted.takeIf { volume.hasMute })
                    if (kotlin.math.abs(observed.db - target) > volume.range.resDb.coerceAtLeast(0.01) ||
                        volume.hasMute && observed.muted != muted) throw DacException(DacErrorCode.VOLUME_UNAVAILABLE, "DAC level hand-back could not be confirmed")
                    logicalVolume.observeAppliedReopen(checkNotNull(selected.session), observed)
                } else if (effective > 0f && effective < 1f) throw DacException(DacErrorCode.VOLUME_UNAVAILABLE, "DAC gain hand-back unavailable")
        } else if (retainedPolicy != null && attachment != null) {
            logicalVolume.observeUnchangedReopen(checkNotNull(selected.session))
        }
            val opened = adopt(selected, request, applyVolume = false, ownerSelector = selector)
            protectedOpened = opened
            protectedIntentRevision++
            protectedGainConfirmed = false
            ProtectedPcmOpenOutcome.Opened(opened, (result as ProtectedUsbOpenResult.Opened).wireToSource)
        } catch (failure: Throwable) {
            val session = selected.session
            var cleanupFailed = false
            try {
                if (session != null) {
                    runCatching { logicalVolume.beginTemporaryHandBack(session) }
                    selected.closeForTemporaryAndroidHandBack(session.info)
                } else selected.close()
            } catch (cleanup: Throwable) { cleanupFailed = true; if (cleanup !== failure) failure.addSuppressed(cleanup) }
            watching?.cancel(); watching = null
            volumeWatching?.cancel(); volumeWatching = null
            if (!cleanupFailed && current?.selected === selected) {
                current = null; mutableSelected.value = null; (volume as MutableStateFlow).value = null
            }
            session?.let { failure.addSuppressed(dev.usbdac.UsbHostSessionHandBack.forSession(it)) }
            if (failure is Error) throw failure
            if (session != null && !cleanupFailed) {
                protectedOpenPending = session.usbHandBack
                ProtectedPcmOpenOutcome.Retiring(failure, session.usbHandBack)
            } else {
                protectedOpenUnresolved = failure
                ProtectedPcmOpenOutcome.Unresolved(failure)
            }
        }
    }
    private fun protectedDirectSelector(policy: dev.usbdac.OutputPolicy, configured: ConfiguredProtectedPcmPolicy? = null): OutputSelector {
        if (!policy.allowDirectUsb || policy.force != null && policy.force != dev.usbdac.OutputKind.DIRECT_USB)
            throw DacException(DacErrorCode.UNSUPPORTED, "Direct USB is excluded by output policy")
        return selectorFactory(context, policy.copy(force = dev.usbdac.OutputKind.DIRECT_USB,
            dacConfig = if (configured?.requireHardwareVolume == true) policy.dacConfig.copy(requireHardwareVolume = true) else policy.dacConfig,
            allowConversion = false, allowWidening = configured?.allowWidening == true))
    }
    internal fun directSession(): dev.usbdac.DacSession? = synchronized(lock) { current?.selected?.session }
    internal fun retainedDirectOutput(): OpenedOutput? = synchronized(lock) { current?.takeIf { it.selected?.session != null } }
    internal fun activeOpenedOutput(): OpenedOutput? = synchronized(lock) { current }

    /** Schedule protected hand-back off the playback worker; proxy follows actual host retirement. */
    internal fun beginTemporaryAndroidHandBack(): TemporaryUsbHandBackOutcome {
        val proxy = MutableStateFlow<UsbHostHandBack>(UsbHostHandBack.Pending)
        val chosen = synchronized(lock) {
            val selected = current?.selected ?: return TemporaryUsbHandBackOutcome.Unresolved(IllegalStateException("Direct output unavailable"))
            val session = selected.session ?: return TemporaryUsbHandBackOutcome.Unresolved(IllegalStateException("Direct session unavailable"))
            val owner = playerDacOwner.activeOwner
            try { logicalVolume.beginTemporaryHandBack(session) }
            catch (failure: Exception) { return TemporaryUsbHandBackOutcome.Unresolved(failure) }
            protectedOpenPending = proxy
            Triple(selected, session, owner)
        }
        val (selected, session, owner) = chosen
        try {
            playerDacOwner.retirementExecutor.execute {
                var failure: Throwable? = null
                try {
                    selected.stream?.terminateForPlayerHandBack()
                    normalizeTemporaryGain(session)
                    try { normalizeClearTransientMute(session) } catch (_: Throwable) {
                        logicalVolume.recordGainNormalization(LogicalDacVolumeSession.GainNormalization.LIMITED)
                    }
                    syncOriginalFenceBeforeHandBack(session)
                } catch (error: Throwable) { failure = error }
                try { selected.closeForTemporaryAndroidHandBack(session.info) } catch (error: Throwable) {
                    if (failure == null) failure = error else failure?.addSuppressed(error)
                }
                synchronized(lock) {
                    if (protectedOpened?.selected === selected) protectedOpened = null
                    if (current?.selected === selected) { current = null; mutableSelected.value = null; (volume as MutableStateFlow).value = null }
                    watching?.cancel(); watching = null; volumeWatching?.cancel(); volumeWatching = null
                }
                val closeFailure = failure
                val actual = session.usbHandBack
                if (actual.value == UsbHostHandBack.Open) {
                    val error = closeFailure ?: IllegalStateException("USB retirement did not start")
                    synchronized(lock) { protectedOpenUnresolved = error }
                    proxy.value = UsbHostHandBack.Failed(error.message ?: error.javaClass.simpleName)
                } else playerDacOwner.receiptScope.launch {
                    val state = actual.first { it is UsbHostHandBack.Released || it is UsbHostHandBack.Detached || it is UsbHostHandBack.Failed }
                    if (state is UsbHostHandBack.Detached) attachmentGenerations.markGone(session.info)
                    val clean = state == UsbHostHandBack.Released || state is UsbHostHandBack.Detached && state.detail == null
                    var completionFailure = closeFailure
                    if (clean && completionFailure == null && owner != null) {
                        try { owner.completeRelease() } catch (error: Throwable) { completionFailure = error }
                    }
                    if (completionFailure != null) {
                        synchronized(lock) { protectedOpenUnresolved = completionFailure }
                        proxy.value = UsbHostHandBack.Failed(completionFailure.message ?: completionFailure.javaClass.simpleName)
                    } else {
                        if (clean) synchronized(lock) { if (playerDacOwner.activeOwner === owner) playerDacOwner.activeOwner = null }
                        proxy.value = state
                    }
                }
            }
        } catch (failure: Throwable) {
            synchronized(lock) { protectedOpenUnresolved = failure }
            proxy.value = UsbHostHandBack.Failed(failure.message ?: failure.javaClass.simpleName)
        }
        return TemporaryUsbHandBackOutcome.Retiring(session, proxy, null)
    }

    override fun close(output: OpenedOutput) {
        val session = synchronized(lock) {
            clearGainWork?.takeIf { it.output === output }?.let {
                it.result.complete(PlayerDeviceControlResult.Superseded(it.intent.generation, "output is retiring")); clearGainWork = null
                output.selected?.volume?.invalidatePlayerFence()
            }
            output.selected?.session?.takeIf { current === output && clearTransientMuteSession === it }
        }
        var failure: Throwable? = null
        if (session != null) {
            try {
                // Closing this exact writer first prevents unmuting discarded queued audio.
                output.selected?.stream?.terminateForPlayerHandBack()
                normalizeClearTransientMute(session)
            } catch (error: Throwable) { failure = error }
        }
        try { closeControllerOutput(output) } catch (error: Throwable) {
            if (failure == null) failure = error else failure.addSuppressed(error)
        }
        failure?.let { throw it }
    }

    private fun retireFinalOriginal(output: OpenedOutput, owner: dev.usbdac.PlayerOwnedOutputSession,
        expected: LogicalDacVolumeSession.Snapshot): StateFlow<UsbHostHandBack> {
        val settled = MutableStateFlow<UsbHostHandBack>(UsbHostHandBack.Pending)
        val session = checkNotNull(output.selected?.session)
        val revision = playerVolumeIntent.get()
        val result = java.util.concurrent.atomic.AtomicReference<dev.usbdac.PlayerControlRestoration?>()
        try {
            playerDacOwner.retirementExecutor.execute {
                try {
                    val receipt = owner.retireFinalWithOriginal {
                        val volume = session.volume
                        val prior = expected.originalControlFence
                        if (volume != null && prior != null && !expected.attachmentLost) {
                            try {
                                val fresh = volume.refreshPlayerOriginal(prior).get(5, java.util.concurrent.TimeUnit.SECONDS)
                                val stillCurrent = {
                                    synchronized(lock) {
                                        val now = logicalVolume.current()
                                        current === output && playerDacOwner.activeOwner === owner && now != null &&
                                            now.generation == expected.generation && !now.attachmentLost &&
                                            now.attachmentGeneration == expected.attachmentGeneration &&
                                            attachmentGenerations.generation(session.info) == expected.attachmentGeneration &&
                                            now.playerGain == expected.playerGain && now.duck == expected.duck && now.muted == expected.muted &&
                                            now.deviceLevel == expected.deviceLevel && now.desiredHardwareDb == expected.desiredHardwareDb &&
                                            playerVolumeIntent.get() == revision
                                    }
                                }
                                if (stillCurrent()) result.set(volume.restorePlayerOriginal(fresh, revision, stillCurrent).get(5, java.util.concurrent.TimeUnit.SECONDS))
                            } catch (_: Exception) { /* A missing/changed fence remains deferred, never reported restored. */ }
                        }
                    }
                    playerDacOwner.receiptScope.launch {
                        val state = receipt.first { it is UsbHostHandBack.Released || it is UsbHostHandBack.Detached || it is UsbHostHandBack.Failed }
                        val retired = state == UsbHostHandBack.Released || state is UsbHostHandBack.Detached && state.detail == null
                        if (!retired) {
                            synchronized(lock) {
                                logicalVolume.finishOriginal(expected.generation, result.get(), false)
                                protectedOpenUnresolved = IllegalStateException("final original-control host retirement unresolved")
                            }
                            settled.value = state
                            return@launch
                        }
                        try {
                            owner.completeRelease()
                            synchronized(lock) {
                                logicalVolume.finishOriginal(expected.generation, result.get(), true)
                                if (current === output) { current = null; currentMapped = false; mutableSelected.value = null; (volume as MutableStateFlow).value = null }
                                if (playerDacOwner.activeOwner === owner) playerDacOwner.activeOwner = null
                                if (finalOriginalPending === output) finalOriginalPending = null
                                if (playerDsdOwner?.selected === output.selected) {
                                    playerDsdOwner = null; playerDsdFinalRequested = false; playerDsdContinuationRequested = false
                                }
                                watching?.cancel(); watching = null; volumeWatching?.cancel(); volumeWatching = null
                                closeReceiptScopeIfSettled()
                            }
                            settled.value = state
                        } catch (failure: Throwable) { synchronized(lock) { protectedOpenUnresolved = failure }; settled.value = UsbHostHandBack.Failed(failure.message ?: failure.javaClass.simpleName) }
                    }
                } catch (failure: Throwable) { synchronized(lock) {
                    logicalVolume.finishOriginal(expected.generation, result.get(), false)
                    protectedOpenUnresolved = failure
                }; settled.value = UsbHostHandBack.Failed(failure.message ?: failure.javaClass.simpleName) }
            }
        } catch (failure: Throwable) {
            logicalVolume.finishOriginal(expected.generation, null, false)
            protectedOpenUnresolved = failure
            settled.value = UsbHostHandBack.Failed(failure.message ?: failure.javaClass.simpleName)
        }
        return settled
    }

    private fun closeControllerOutput(output: OpenedOutput) = synchronized(lock) {
        if (current !== output) return@synchronized
        val adopted = playerDacOwner.activeOwner
        if (adopted != null) {
            val logical = logicalVolume.current()
            if (logical?.handBack == dev.usbdac.HandBack.RESTORE_ORIGINAL) {
                if (finalOriginalPending === output) return@synchronized
                check(finalOriginalPending == null)
                finalOriginalPending = output
                retireFinalOriginal(output, adopted, logical)
                return@synchronized
            }
            val session = checkNotNull(output.selected?.session)
            try { output.output.close() } catch (failure: Throwable) { mappedRetirementFailure = failure; throw failure }
            playerDacOwner.receiptScope.launch {
                val receipt = session.usbHandBack.first { it is UsbHostHandBack.Released || it is UsbHostHandBack.Detached || it is UsbHostHandBack.Failed }
                if (receipt == UsbHostHandBack.Released || receipt is UsbHostHandBack.Detached && receipt.detail == null) {
                    try {
                        adopted.completeRelease()
                        synchronized(lock) {
                            if (current === output) {
                                logicalVolume.retireDirectOnClose(session)
                                current = null; currentMapped = false; mutableSelected.value = null; (volume as MutableStateFlow).value = null
                                playerDacOwner.activeOwner = null
                                watching?.cancel(); watching = null; volumeWatching?.cancel(); volumeWatching = null
                            }
                            closeReceiptScopeIfSettled()
                        }
                    } catch (failure: Throwable) { synchronized(lock) { mappedRetirementFailure = failure } }
                } else synchronized(lock) { mappedRetirementFailure = IllegalStateException("DAC output retirement failed: $receipt") }
            }
            return@synchronized
        }
        if (protectedOpened === output) protectedOpened = null
        watching?.cancel()
        watching = null
        volumeWatching?.cancel()
        volumeWatching = null
        levelBeforeDucking = null
        try {
            output.output.close()
            output.selected?.session?.let(logicalVolume::retireDirectOnClose)
        } catch (error: Throwable) {
            if (currentMapped) mappedRetirementFailure = error
            throw error
        } finally {
            if (!currentMapped || mappedRetirementFailure == null) {
                if (current === output) current = null
                currentMapped = false
                mutableSelected.value = null
                (volume as MutableStateFlow).value = null
            }
        }
    }
    // endregion

    // region controller-volume
    /** Stage clear PCM gain/mute on the volume worker and admit no new frames until confirmed. */
    private fun beginClearGain(output: OpenedOutput, intent: LogicalDacVolumeSession.Snapshot, attempt: Int = 0) {
        val selected = output.selected ?: return
        val session = selected.session ?: return
        val volume = selected.volume ?: return
        if (!volume.hasMute) return
        val result = java.util.concurrent.CompletableFuture<PlayerDeviceControlResult>()
        val work = ClearGainWork(output, intent, playerVolumeIntent.incrementAndGet(), result, System.nanoTime() + 5_000_000_000L)
        clearGainWork?.result?.complete(PlayerDeviceControlResult.Superseded(clearGainWork?.intent?.generation, "gain intent changed"))
        clearGainWork = work
        volume.readPlayerBoundary(playerDacOwner.token, work.sequence).whenComplete { boundary, error ->
            if (result.isDone) return@whenComplete
            if (error != null || boundary == null) {
                result.complete(PlayerDeviceControlResult.Unavailable(intent.generation, "gain readback failed")); return@whenComplete
            }
            val valid = synchronized(lock) {
                current === output && clearGainWork === work && logicalVolume.ownsDirect(session) &&
                    session.state.value == dev.usbdac.DacState.STREAMING && session.usbHandBack.value == UsbHostHandBack.Open && playerDacOwner.retained == null && playerDacOwner.retiring == null &&
                    logicalVolume.current()?.let { it.generation == intent.generation && it.playerGain == intent.playerGain &&
                        it.duck == intent.duck && it.muted == intent.muted && it.desiredHardwareDb == intent.desiredHardwareDb } == true
            }
            if (!valid || boundary.writeSequenceAtEnqueue != boundary.writeSequenceAtReadback || boundary.writeSequenceAtReadback != volume.playerWriteSequence()) {
                result.complete(PlayerDeviceControlResult.Superseded(intent.generation, "gain intent changed before readback")); return@whenComplete
            }
            val last = intent.lastHardware
            val acknowledgedLevel = boundary.lastLevelWrite?.state
            val externalLevel = boundary.lastLevelWrite?.ownerToken !== playerDacOwner.token || acknowledgedLevel == null ||
                kotlin.math.abs(acknowledgedLevel.db - boundary.state.db) > volume.range.resDb.coerceAtLeast(0.01)
            val externalMute = boundary.lastMuteWrite?.ownerToken !== playerDacOwner.token ||
                boundary.lastMuteWrite?.state?.muted != boundary.state.muted
            if (last != null && (externalLevel && kotlin.math.abs(last.db - boundary.state.db) > volume.range.resDb.coerceAtLeast(0.01) ||
                    externalMute && last.muted != boundary.state.muted)) {
                if (attempt != 0) { result.complete(PlayerDeviceControlResult.Unavailable(intent.generation, "hardware gain changed during retry")); return@whenComplete }
                synchronized(lock) {
                    if (clearGainWork === work && current === output) {
                        volume.excludePlayerOriginalControls(externalLevel, externalMute)
                        logicalVolume.observePlayerBoundary(session, boundary.state, externalLevel, externalMute)
                        logicalVolume.current()?.let { beginClearGain(output, it, 1) }
                    }
                }
                return@whenComplete
            }
            val gain = intent.playerGain * intent.duck
            val base = intent.desiredHardwareDb
            val target = if (gain == 0f) boundary.state.db else base?.plus(20.0 * log10(gain.toDouble()))
            if (target == null || !target.isFinite() || target !in volume.range.minDb..volume.range.maxDb) {
                result.complete(PlayerDeviceControlResult.Unavailable(intent.generation, "DAC gain cannot be represented")); return@whenComplete
            }
            val mute = intent.muted || gain == 0f
            if (result.isDone || System.nanoTime() >= work.deadlineNs) {
                result.complete(PlayerDeviceControlResult.Unavailable(intent.generation, "gain confirmation expired")); return@whenComplete
            }
            volume.applyPlayerBoundary(playerDacOwner.token, work.sequence, boundary.writeSequenceAtReadback, boundary.state, target, mute)
                .whenComplete { applied, failure ->
                    val stillCurrent = synchronized(lock) {
                        current === output && clearGainWork === work && logicalVolume.ownsDirect(session) &&
                            session.usbHandBack.value == UsbHostHandBack.Open && logicalVolume.current()?.let {
                                it.generation == intent.generation && it.playerGain == intent.playerGain && it.duck == intent.duck &&
                                    it.muted == intent.muted && it.desiredHardwareDb == intent.desiredHardwareDb
                            } == true
                    }
                    if (!stillCurrent || applied != null && applied.writeSequenceAtReadback != volume.playerWriteSequence())
                        result.complete(PlayerDeviceControlResult.Superseded(intent.generation, "gain intent was superseded"))
                    else if (failure != null || applied == null)
                        result.complete(PlayerDeviceControlResult.Unavailable(intent.generation, "DAC gain was not confirmed"))
                    else {
                        synchronized(lock) { clearTransientMuteSession = if (gain == 0f && !intent.muted) session else null }
                        logicalVolume.observedHardware(session, applied.state, gain.takeIf { it > 0f }, base)
                        result.complete(PlayerDeviceControlResult.Applied(intent.generation))
                    }
                }
        }
    }

    override fun playerGainReady(output: OpenedOutput): Boolean {
        val work = synchronized(lock) { clearGainWork?.takeIf { it.output === output } } ?: return true
        if (!work.result.isDone) {
            if (System.nanoTime() >= work.deadlineNs) {
                work.result.complete(PlayerDeviceControlResult.Unavailable(work.intent.generation, "DAC gain confirmation timed out"))
                throw DacException(DacErrorCode.VOLUME_UNAVAILABLE, "DAC gain confirmation timed out")
            }
            return false
        }
        return when (val outcome = work.result.getNow(null)) {
            is PlayerDeviceControlResult.Applied -> true
            is PlayerDeviceControlResult.Superseded -> throw DacException(DacErrorCode.VOLUME_UNAVAILABLE, outcome.message)
            is PlayerDeviceControlResult.Unavailable -> throw DacException(DacErrorCode.VOLUME_UNAVAILABLE, outcome.message)
            else -> throw DacException(DacErrorCode.VOLUME_UNAVAILABLE, "DAC gain confirmation unavailable")
        }
    }

    internal fun requestDeviceIntent(level: Float? = null, db: Double? = null, muted: Boolean? = null): java.util.concurrent.CompletableFuture<PlayerDeviceControlResult> {
        val result = java.util.concurrent.CompletableFuture<PlayerDeviceControlResult>()
        if (level != null && db != null || level == null && db == null && muted == null ||
            level != null && (!level.isFinite() || level !in 0f..1f) || db != null && !db.isFinite()) {
            result.complete(PlayerDeviceControlResult.Rejected(null, "invalid device volume intent")); return result
        }
        val prepared = synchronized(lock) {
            if (finalOriginalPending != null) {
                result.complete(PlayerDeviceControlResult.Unavailable(null, "DAC control finalization is in progress")); return result
            }
            val previous = logicalVolume.current() ?: run {
                result.complete(PlayerDeviceControlResult.Unsupported(null, "no DAC control is bound")); return result
            }
            if (db != null && previous.hardwareRange?.let { db in it.minDb..it.maxDb } != true) {
                result.complete(PlayerDeviceControlResult.Rejected(previous.generation, "dB is outside the DAC control range")); return result
            }
            val mute = muted ?: previous.muted
            if (db != null) logicalVolume.setDeviceDbIntent(db, mute)
            else if (level != null) logicalVolume.setDeviceIntent(level, mute)
            else logicalVolume.setDeviceMuteIntent(mute)
            val intent = checkNotNull(logicalVolume.current())
            val output = current
            Triple(intent, output, output?.selected?.volume)
        }
        val (intent, output, volume) = prepared
        if (output == null || volume == null) {
            notifyLogicalVolume(intent)
            result.complete(PlayerDeviceControlResult.Unavailable(intent.generation, "device intent retained while direct controls are unavailable")); return result
        }
        if ((muted != null || intent.muted) && !volume.hasMute) {
            result.complete(PlayerDeviceControlResult.Unsupported(intent.generation, "DAC mute is unsupported")); return result
        }
        val directSession = output.selected?.session
        val live = synchronized(lock) {
            directSession != null && current === output && logicalVolume.ownsDirect(directSession) &&
                directSession.state.value == dev.usbdac.DacState.STREAMING && directSession.usbHandBack.value == UsbHostHandBack.Open &&
                playerDacOwner.retained == null && playerDacOwner.retiring == null
        }
        if (!live) {
            volume.invalidatePlayerFence()
            notifyLogicalVolume(intent)
            result.complete(PlayerDeviceControlResult.Unavailable(intent.generation, "device intent retained while direct output retires")); return result
        }
        val gain = intent.playerGain * intent.duck
        val desired = intent.desiredHardwareDb
        val muteOnly = level == null && db == null
        val target = if (desired != null && gain > 0f) desired + 20.0 * log10(gain.toDouble()) else null
        if (!muteOnly && (target == null || !target.isFinite() || target !in volume.range.minDb..volume.range.maxDb)) {
            result.complete(PlayerDeviceControlResult.Unavailable(intent.generation, "safe DAC gain is unavailable")); return result
        }
        val sequence = playerVolumeIntent.incrementAndGet()
        synchronized(lock) {
            if (playerDacOwner.disposed) { result.complete(PlayerDeviceControlResult.Unavailable(intent.generation, "Player is released")); return result }
            playerDacOwner.pendingControls.add(result)
        }
        result.whenComplete { _, _ -> synchronized(lock) { playerDacOwner.pendingControls.remove(result) } }
        val pendingWrite = java.util.concurrent.atomic.AtomicReference<java.util.concurrent.CompletableFuture<dev.usbdac.PlayerVolumeBoundary>?>()
        val pendingRead = volume.readPlayerBoundary(playerDacOwner.token, sequence)
        playerDacOwner.receiptScope.launch {
            kotlinx.coroutines.delay(5_000)
            if (result.complete(PlayerDeviceControlResult.Unavailable(intent.generation, "DAC control acknowledgement timed out"))) {
                pendingRead.cancel(false); pendingWrite.get()?.cancel(false)
            }
        }
        pendingRead.whenComplete { boundary, readError ->
            if (result.isDone) return@whenComplete
            if (readError != null || boundary == null) {
                result.complete(PlayerDeviceControlResult.Unavailable(intent.generation, "DAC readback failed")); return@whenComplete
            }
            val stillCurrent = synchronized(lock) {
                val now = logicalVolume.current()
                current === output && directSession != null && logicalVolume.ownsDirect(directSession) &&
                    directSession.usbHandBack.value == UsbHostHandBack.Open && playerDacOwner.retained == null && playerDacOwner.retiring == null &&
                    now != null && now.generation == intent.generation && now.deviceLevel == intent.deviceLevel &&
                    now.desiredHardwareDb == intent.desiredHardwareDb && now.muted == intent.muted &&
                    now.playerGain == intent.playerGain && now.duck == intent.duck
            }
            if (!stillCurrent || boundary.writeSequenceAtEnqueue != boundary.writeSequenceAtReadback || boundary.writeSequenceAtReadback != volume.playerWriteSequence()) {
                result.complete(PlayerDeviceControlResult.Superseded(intent.generation, "DAC intent changed before readback")); return@whenComplete
            }
            val write = volume.applyPlayerBoundary(playerDacOwner.token, sequence, boundary.writeSequenceAtReadback, boundary.state,
                target ?: boundary.state.db, intent.muted.takeIf { volume.hasMute })
            pendingWrite.set(write)
            if (result.isDone) write.cancel(false)
            write.whenComplete { applied, error ->
                val currentIntent = synchronized(lock) { current === output && directSession != null && logicalVolume.ownsDirect(directSession) &&
                    directSession.usbHandBack.value == UsbHostHandBack.Open && playerDacOwner.retained == null && playerDacOwner.retiring == null && logicalVolume.current()?.let {
                    it.generation == intent.generation && it.deviceLevel == intent.deviceLevel && it.desiredHardwareDb == intent.desiredHardwareDb &&
                        it.muted == intent.muted && it.playerGain == intent.playerGain && it.duck == intent.duck
                } == true }
                if (!currentIntent || applied != null && applied.writeSequenceAtReadback != volume.playerWriteSequence())
                    result.complete(PlayerDeviceControlResult.Superseded(intent.generation, "DAC intent was superseded"))
                else if (error != null || applied == null)
                    result.complete(PlayerDeviceControlResult.Unavailable(intent.generation, "DAC write or readback failed"))
                else {
                    val session = output.selected?.session
                    session?.let { logicalVolume.observedHardware(it, applied.state, gain, desired) }
                    val priorFence = logicalVolume.current()?.originalControlFence
                    if (session != null && priorFence != null) {
                        volume.refreshPlayerOriginal(priorFence, explicitLevel = level != null || db != null, explicitMute = muted != null)
                            .whenComplete { fence, fenceFailure ->
                                val stillCurrent = synchronized(lock) { current === output && logicalVolume.ownsDirect(session) &&
                                    logicalVolume.current()?.let { it.generation == intent.generation && it.deviceLevel == intent.deviceLevel &&
                                        it.desiredHardwareDb == intent.desiredHardwareDb && it.muted == intent.muted } == true }
                                if (fenceFailure == null && fence != null && stillCurrent) logicalVolume.recordOriginalFence(session, fence)
                                else if (fenceFailure != null) logicalVolume.markOriginalUnavailable()
                                logicalVolume.current()?.let(::notifyLogicalVolume)
                                result.complete(PlayerDeviceControlResult.Applied(intent.generation))
                            }
                    } else {
                        logicalVolume.current()?.let(::notifyLogicalVolume)
                        result.complete(PlayerDeviceControlResult.Applied(intent.generation))
                    }
                }
            }
        }
        return result
    }

    internal fun requestPlayerGainConfirmation(): java.util.concurrent.CompletableFuture<PlayerDeviceControlResult> {
        synchronized(lock) {
            clearGainWork?.let { work ->
                val intent = logicalVolume.current()
                if (work.output === current && intent != null && intent.generation == work.intent.generation && intent.playerGain == work.intent.playerGain &&
                    intent.duck == work.intent.duck && intent.muted == work.intent.muted) return work.result
            }
        }
        val result = java.util.concurrent.CompletableFuture<PlayerDeviceControlResult>()
        val captured = synchronized(lock) {
            val intent = logicalVolume.current() ?: run {
                result.complete(PlayerDeviceControlResult.Unsupported(null, "no DAC control is bound")); return result
            }
            val output = current
            val volume = output?.selected?.volume
            val session = output?.selected?.session
            if (output == null || volume == null || session == null || !logicalVolume.ownsDirect(session) ||
                session.state.value != dev.usbdac.DacState.STREAMING || session.usbHandBack.value != UsbHostHandBack.Open ||
                playerDacOwner.retained != null || playerDacOwner.retiring != null) {
                result.complete(PlayerDeviceControlResult.Unavailable(intent.generation, "direct gain readback is unavailable")); return result
            }
            if (playerDacOwner.disposed) {
                result.complete(PlayerDeviceControlResult.Unavailable(intent.generation, "Player is released")); return result
            }
            playerDacOwner.pendingControls.add(result)
            Triple(intent, output, volume)
        }
        result.whenComplete { _, _ -> synchronized(lock) { playerDacOwner.pendingControls.remove(result) } }
        val (intent, output, volume) = captured
        val sequence = playerVolumeIntent.incrementAndGet()
        val read = volume.readPlayerBoundary(playerDacOwner.token, sequence)
        playerDacOwner.receiptScope.launch {
            kotlinx.coroutines.delay(5_000)
            if (result.complete(PlayerDeviceControlResult.Unavailable(intent.generation, "DAC gain acknowledgement timed out"))) read.cancel(false)
        }
        read.whenComplete { boundary, failure ->
            if (!result.isDone) {
                val same = synchronized(lock) { current === output && output.selected?.session?.let { session ->
                    logicalVolume.ownsDirect(session) && session.usbHandBack.value == UsbHostHandBack.Open
                } == true && playerDacOwner.retained == null && playerDacOwner.retiring == null && logicalVolume.current()?.let {
                    it.generation == intent.generation && it.playerGain == intent.playerGain && it.duck == intent.duck &&
                        it.muted == intent.muted && it.desiredHardwareDb == intent.desiredHardwareDb
                } == true }
                val gain = intent.playerGain * intent.duck
                val target = if (gain > 0f) intent.desiredHardwareDb?.plus(20.0 * log10(gain.toDouble())) else null
                when {
                    !same || boundary != null && boundary.writeSequenceAtReadback != volume.playerWriteSequence() ->
                        result.complete(PlayerDeviceControlResult.Superseded(intent.generation, "gain intent was superseded"))
                    failure != null || boundary == null || boundary.writeSequenceAtEnqueue != boundary.writeSequenceAtReadback ->
                        result.complete(PlayerDeviceControlResult.Unavailable(intent.generation, "gain readback failed"))
                    (intent.muted || gain == 0f && synchronized(lock) {
                        transientZeroHardwareMute && protectedOpened === output || clearTransientMuteSession === output.selected?.session
                    }) && boundary.state.muted == true ->
                        result.complete(PlayerDeviceControlResult.Applied(intent.generation))
                    target != null && kotlin.math.abs(boundary.state.db - target) <= volume.range.resDb.coerceAtLeast(0.01) && boundary.state.muted != true ->
                        result.complete(PlayerDeviceControlResult.Applied(intent.generation))
                    else -> result.complete(PlayerDeviceControlResult.Unavailable(intent.generation, "DAC did not confirm requested gain"))
                }
            }
        }
        return result
    }

    override fun setVolumeMultiplier(multiplier: Float) {
        val intent = synchronized(lock) {
            if (finalOriginalPending != null) return@synchronized null
            this.multiplier = multiplier
            logicalVolume.current()?.let { logicalVolume.setIntent(multiplier.coerceIn(0f, 1f), it.muted, 1f) }
            val output = current
            val snapshot = logicalVolume.current()
            if (output != null && protectedOpened !== output && output.selected?.session != null && output.selected?.volume?.hasMute == true && snapshot != null &&
                playerDacOwner.retained == null && playerDacOwner.retiring == null)
                beginClearGain(output, snapshot)
            else if (playerDacOwner.retained == null && playerDacOwner.retiring == null) applyMultiplier(output?.selected?.volume)
            else output?.selected?.volume?.invalidatePlayerFence()
            logicalVolume.current()
        }
        intent?.let { notifyLogicalVolume(it) }
    }

    /** Router-owned protected/Android legs retain logical gain without invoking legacy pause. */
    private var protectedGainConfirmed = true
    private var transientZeroHardwareMute = false
    private var protectedIntentRevision = 0L
    private var confirmedIntentRevision = -1L
    internal fun protectedGainAvailable(): Boolean = synchronized(lock) { protectedGainConfirmed }
    internal fun setProtectedVolumeMultiplier(value: Float, notify: Boolean = true): Boolean {
        val intent = synchronized(lock) {
            if (finalOriginalPending != null) return true
            multiplier = value.coerceIn(0f, 1f)
            logicalVolume.current()?.let { logicalVolume.setIntent(multiplier, it.muted, 1f) }
            protectedIntentRevision++
            logicalVolume.current()
        }
        val confirmed = confirmPendingProtectedGain()
        if (notify) intent?.let { notifyLogicalVolume(it) }
        return confirmed
    }

    /** Called only by the playback owner; reads the latest intent rather than a posted snapshot. */
    internal fun confirmPendingProtectedGain(): Boolean {
        repeat(4) {
            val work = synchronized(lock) {
                if (confirmedIntentRevision == protectedIntentRevision) return protectedGainConfirmed
                val output = current
                val intent = logicalVolume.current()
                if (output == null || protectedOpened !== output || intent == null) return true
                GainWork(output, intent, protectedIntentRevision, levelBeforeDucking)
            }
            val outcome = confirmProtectedGain(work)
            val settled = synchronized(lock) {
                val latest = logicalVolume.current()
                if (current !== work.output || protectedOpened !== work.output || protectedIntentRevision != work.revision ||
                    latest == null || latest.generation != work.intent.generation || latest.playerGain != work.intent.playerGain ||
                    latest.duck != work.intent.duck || latest.muted != work.intent.muted ||
                    latest.deviceLevel != work.intent.deviceLevel || latest.desiredHardwareDb != work.intent.desiredHardwareDb) false
                else {
                    protectedGainConfirmed = outcome.supported
                    confirmedIntentRevision = work.revision
                    if (outcome.supported) {
                        transientZeroHardwareMute = outcome.gain == 0f && !work.intent.muted && outcome.observed?.muted == true
                        levelBeforeDucking = outcome.base.takeIf { outcome.gain > 0f && outcome.gain < 1f }
                        val state = outcome.observed
                        if (state != null) work.output.selected?.session?.let {
                            logicalVolume.observedHardware(it, state, outcome.gain.takeIf { gain -> gain > 0f }, outcome.base)
                        }
                    }
                    true
                }
            }
            if (settled) return outcome.supported
        }
        return false
    }

    /** Call after the protected ring has stopped, before handing the physical device back. */
    internal enum class MuteNormalization { CONFIRMED, RETRY, UNKNOWN }
    internal fun normalizeTransientMuteForHandBack(): MuteNormalization {
        val work = synchronized(lock) {
            val output = current ?: return MuteNormalization.CONFIRMED
            val intent = logicalVolume.current() ?: return MuteNormalization.UNKNOWN
            if (protectedOpened !== output || !transientZeroHardwareMute) return MuteNormalization.CONFIRMED
            Triple(output, intent, protectedIntentRevision)
        }
        val volume = work.first.selected?.volume ?: return MuteNormalization.UNKNOWN
        val state = try { volume.applyInitialHandoff(volume.state.value.db, work.second.muted) } catch (_: Exception) { return MuteNormalization.UNKNOWN }
        return synchronized(lock) {
            val latest = logicalVolume.current()
            if (current !== work.first || protectedOpened !== work.first || protectedIntentRevision != work.third ||
                latest == null || latest.generation != work.second.generation || latest.muted != work.second.muted) MuteNormalization.RETRY
            else if (state.muted != latest.muted) MuteNormalization.UNKNOWN
            else { transientZeroHardwareMute = false; work.first.selected?.session?.let { logicalVolume.observedHardware(it, state, null, latest.desiredHardwareDb) }; MuteNormalization.CONFIRMED }
        }
    }

    private data class GainWork(val output: OpenedOutput, val intent: LogicalDacVolumeSession.Snapshot, val revision: Long, val priorBase: Double?)
    private data class GainResult(val supported: Boolean, val observed: dev.usbdac.VolumeState?, val base: Double?, val gain: Float)
    private fun confirmProtectedGain(work: GainWork): GainResult {
        val intent = work.intent
        val selected = work.output.selected
        val volume = selected?.volume
        var supported = true
        var observed: dev.usbdac.VolumeState? = null
        var base: Double? = null
        val gain = (intent.playerGain * intent.duck).coerceIn(0f, 1f)
        if (gain == 0f && volume?.hasMute == true) {
            try {
                // Keep already queued PCM silent while effective gain is zero;
                // the distinct user mute intent is restored when gain rises.
                val state = volume.applyInitialHandoff(volume.state.value.db, true)
                if (state.muted != true) supported = false
                else observed = state
            } catch (_: Exception) { supported = false }
        }
        if (gain > 0f) {
            if (volume == null) supported = gain >= 1f
            else {
                val currentBase = intent.desiredHardwareDb ?: work.priorBase ?: volume.state.value.db
                base = currentBase
                val target = if (gain >= 1f) currentBase else currentBase + 20 * log10(gain.toDouble())
                if (!target.isFinite() || target < volume.range.minDb || target > volume.range.maxDb) supported = false
                else {
                    try {
                        val intendedMute = intent.muted.takeIf { volume.hasMute }
                        val state = volume.applyInitialHandoff(target, intendedMute)
                        if (kotlin.math.abs(state.db - target) > volume.range.resDb.coerceAtLeast(0.01) ||
                            intendedMute != null && state.muted != intendedMute) supported = false else observed = state
                    } catch (_: Exception) { supported = false }
                }
            }
        }
        return GainResult(supported, observed, base ?: intent.desiredHardwareDb, gain)
    }

    internal fun applyLogicalVolumeIntent(value: LogicalDacVolumeSession.Snapshot) {
        var unavailable = false
        synchronized(lock) {
            if (protectedOpened != null && protectedOpened === current) protectedIntentRevision++
            else {
                val selectedVolume = current?.selected?.volume
                if (selectedVolume != null) {
                    val base = value.desiredHardwareDb
                    if (base != null && multiplier > 0f) {
                        val target = base + 20 * log10(multiplier.toDouble())
                        levelBeforeDucking = base.takeIf { multiplier < 1f }
                        selectedVolume.setPlayerDb(playerDacOwner.token, playerVolumeIntent.incrementAndGet(), target)
                    }
                    if (selectedVolume.hasMute) selectedVolume.setPlayerMute(playerDacOwner.token, playerVolumeIntent.incrementAndGet(), value.muted)
                    else if (value.muted) unavailable = true
                }
            }
        }
        if (unavailable) onAttenuationUnavailable?.invoke()
        notifyLogicalVolume(value)
    }

    internal fun fallbackGain(sameAttachment: Boolean, mixerDb: Float?): LogicalDacVolumeSession.AndroidGain? =
        logicalVolume.androidGain(sameAttachment, mixerDb)

    internal fun finishLogicalVolume() = synchronized(lock) {
        if (playerDacOwner.failedClearRetiring) {
            playerDacOwner.failedClearFinalRequested = true
            return@synchronized
        }
        if (playerDsdOwner != null || playerDsdPending != null) {
            playerDsdFinalRequested = true
            return@synchronized
        }
        if (playerDacOwner.retiring != null || playerDacOwner.retained != null || playerDacOwner.activeOwner != null || playerDacOwner.failedClearRetiring || playerAndroidFinalPending) {
            playerDacOwner.finalizeAfterRetirement = true
            return@synchronized
        }
        logicalVolume.current()?.let { logicalVolume.finish(it.generation, it.handBack) }
    }

    /** Pauses are the player's job; this is what the listener is told. */
    fun explain(message: String) {
        mutableNotice.value = message
    }

    // Ducking on a direct stream: Android's mixer is not in the path, so the DAC's own volume does it.
    internal var onAttenuationUnavailable: (() -> Unit)? = null

    private fun applyMultiplier(volume: DacVolume?) {
        if (volume == null) { if (multiplier < 1f) onAttenuationUnavailable?.invoke(); return }
        if (multiplier <= 0f) { onAttenuationUnavailable?.invoke(); return }
        val base = levelBeforeDucking
        if (multiplier >= 1f) {
            if (base != null) volume.setPlayerDb(playerDacOwner.token, playerVolumeIntent.incrementAndGet(), base)
            levelBeforeDucking = null
        } else {
            val restore = base ?: logicalVolume.current()?.desiredHardwareDb ?: volume.state.value.db
            levelBeforeDucking = restore
            val target = restore + 20 * log10(multiplier.toDouble())
            if (!target.isFinite() || target < volume.range.minDb || target >= restore || volume.range.minDb >= restore) {
                onAttenuationUnavailable?.invoke()
                return
            }
            volume.setPlayerDb(playerDacOwner.token, playerVolumeIntent.incrementAndGet(), target)
        }
    }
    // endregion
}
