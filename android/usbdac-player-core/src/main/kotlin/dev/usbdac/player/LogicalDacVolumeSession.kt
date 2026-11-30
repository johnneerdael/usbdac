package dev.usbdac.player

import dev.usbdac.DacDeviceInfo
import dev.usbdac.DacSession
import dev.usbdac.HandBack
import dev.usbdac.OutputPolicy
import dev.usbdac.StartupVolume
import dev.usbdac.UsbHostHandBack
import dev.usbdac.VolumeRange
import dev.usbdac.VolumeState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.log10
import kotlin.math.pow

/** Player-owned level intent spanning direct USB and Android output legs. */
internal class LogicalDacVolumeSession {
    data class Snapshot(
        val generation: Long,
        val attachment: DacDeviceInfo,
        val originalDb: List<Double>?,
        val originalMute: Boolean?,
        val handBack: HandBack,
        val lastHardware: VolumeState?,
        val hardwareRange: VolumeRange?,
        val playerGain: Float,
        val deviceLevel: Float,
        val desiredHardwareDb: Double?,
        val muted: Boolean,
        val duck: Float,
        val hardwareAppliedGain: Float?,
        val unduckedHardwareDb: Double?,
        val restoration: Restoration,
        val attachmentGeneration: Long = 0,
        val attachmentLost: Boolean = false,
        val gainNormalization: GainNormalization = GainNormalization.NOT_NEEDED,
        val originalControlFence: dev.usbdac.PlayerOriginalControlFence? = null,
        val originalRestoration: dev.usbdac.PlayerControlRestoration? = null,
    )

    enum class GainNormalization { NOT_NEEDED, APPLIED, EXTERNAL_CHANGE, LIMITED }
    enum class Restoration { OWNED_SESSION, DEFERRED, COMPLETE, UNAVAILABLE, UNRESOLVED }
    enum class Continuity { RETAINED_HARDWARE, LIMITED_HARDWARE_GAIN, BEST_EFFORT_OTHER_ROUTE }
    data class AndroidGain(val gain: Float, val continuity: Continuity, val mixerDb: Float?, val softwareHeadroomLimited: Boolean = false)

    private val mutableSnapshots = MutableStateFlow<Snapshot?>(null)
    val snapshots: StateFlow<Snapshot?> get() = mutableSnapshots
    private var snapshot: Snapshot? = null
        set(value) { field = value; mutableSnapshots.value = value }
    private var direct: DacSession? = null
    private var temporary: DacSession? = null
    private var originalSession: DacSession? = null
    private var nextGeneration = 0L
    private var retiredSnapshot: Snapshot? = null
    private var deferredOriginal: Snapshot? = null
    private var deferredHandBack: StateFlow<UsbHostHandBack>? = null
    private var deferredReacquisitionAuthorized = false
    private var resumedDeferred = false
    private data class FallbackBaseline(val deviceLevel: Float, val playerGain: Float, val duck: Float, val muted: Boolean,
        val desiredHardwareDb: Double?, val physicalGain: Float?)
    private var fallbackBaseline: FallbackBaseline? = null

    @Synchronized fun current(): Snapshot? = snapshot
    @Synchronized fun ownsDirect(session: DacSession): Boolean = direct === session && temporary == null
    @Synchronized fun ownsForHandBack(session: DacSession): Boolean = (direct === session || temporary === session) && snapshot?.attachmentLost == false
    @Synchronized fun recordGainNormalization(result: GainNormalization) { snapshot = snapshot?.copy(gainNormalization = result) }
    @Synchronized fun temporaryHandBack(): StateFlow<UsbHostHandBack>? = temporary?.usbHandBack

    /** Ordinary final close ends only the logical generation owned by this session. */
    @Synchronized fun retireDirectOnClose(session: DacSession): Restoration? {
        val current = snapshot ?: return null
        if (direct !== session || !sameAttachment(current.attachment, session.info)) return null
        return finish(current.generation, current.handBack)
    }

    /** Captures the original controls once and retains them across replacement sessions. */
    @Synchronized fun bindDirect(session: DacSession, playerGain: Float, muted: Boolean, duck: Float, attachmentGeneration: Long = 0) {
        require(playerGain.isFinite() && playerGain in 0f..1f && duck.isFinite() && duck in 0f..1f)
        val volume = session.volume
        val state = volume?.state?.value
        val deferred = deferredOriginal?.takeIf { deferredReacquisitionAuthorized && deferredHandBack?.value == UsbHostHandBack.Released &&
            !it.attachmentLost && it.attachmentGeneration == attachmentGeneration && sameAttachment(it.attachment, session.info) }
        val prior = snapshot?.takeIf { !it.attachmentLost && it.attachmentGeneration == attachmentGeneration && sameAttachment(it.attachment, session.info) } ?: deferred
        resumedDeferred = deferred != null && prior === deferred
        if (resumedDeferred) { deferredOriginal = null; deferredHandBack = null; deferredReacquisitionAuthorized = false }
        if (prior == null) {
            snapshot?.let { retiredSnapshot = it.copy(restoration = if (it.attachmentLost) Restoration.UNAVAILABLE else Restoration.DEFERRED) }
            originalSession = session
            nextGeneration = Math.addExact(nextGeneration, 1L)
        }
        snapshot = Snapshot(prior?.generation ?: nextGeneration, session.info, if (prior != null) prior.originalDb else volume?.startup?.originalDb?.toList(),
            if (prior != null) prior.originalMute else state?.muted, prior?.handBack ?: session.config.handBack, state, volume?.range,
            prior?.playerGain ?: playerGain, prior?.deviceLevel ?: (state?.fraction?.takeIf { it.isFinite() }?.coerceIn(0.0, 1.0)?.toFloat() ?: 1f),
            prior?.desiredHardwareDb ?: state?.db, prior?.muted ?: muted, prior?.duck ?: duck,
            prior?.hardwareAppliedGain, prior?.unduckedHardwareDb, Restoration.OWNED_SESSION, attachmentGeneration, false,
            prior?.gainNormalization ?: GainNormalization.NOT_NEEDED, prior?.originalControlFence)
        direct = session
        temporary = null
        fallbackBaseline = null
    }

    @Synchronized fun originalClaim(attachment: DacDeviceInfo, attachmentGeneration: Long): dev.usbdac.PlayerOriginalControlFence? {
        val current = snapshot
        if (current != null) {
            val retired = temporary ?: return null
            if (current.attachmentLost || current.attachmentGeneration != attachmentGeneration || !sameAttachment(current.attachment, attachment) ||
                retired.usbHandBack.value != UsbHostHandBack.Released) return null
            return current.originalControlFence
        }
        val deferred = deferredOriginal ?: return null
        if (!deferredReacquisitionAuthorized || deferred.attachmentLost || deferred.attachmentGeneration != attachmentGeneration ||
            !sameAttachment(deferred.attachment, attachment) || deferredHandBack?.value != UsbHostHandBack.Released) return null
        return deferred.originalControlFence
    }
    @Synchronized fun markOriginalUnavailable() { snapshot = snapshot?.copy(restoration = Restoration.UNAVAILABLE) }
    /** Explicit user selection is required before an Android-ended obligation can be claimed. */
    @Synchronized fun authorizeDeferredReacquisition() {
        deferredReacquisitionAuthorized = deferredOriginal != null && deferredHandBack?.value == UsbHostHandBack.Released
    }
    @Synchronized fun consumeDeferredResume(): Boolean = resumedDeferred.also { resumedDeferred = false }
    @Synchronized fun recordOriginalFence(session: DacSession, fence: dev.usbdac.PlayerOriginalControlFence): Boolean {
        val current = snapshot ?: return false
        if ((direct !== session && temporary !== session) || current.attachmentLost ||
            current.attachmentGeneration != fence.attachmentGeneration || !sameAttachment(current.attachment, session.info)) return false
        snapshot = current.copy(originalControlFence = fence)
        return true
    }

    /** A positively observed detach retires original-control authority for this physical generation. */
    @Synchronized fun markAttachmentGone(attachment: DacDeviceInfo, attachmentGeneration: Long) {
        deferredOriginal?.let { deferred ->
            if (deferred.attachmentGeneration == attachmentGeneration && sameAttachment(deferred.attachment, attachment)) {
                deferredOriginal = deferred.copy(attachmentLost = true, restoration = Restoration.UNAVAILABLE)
                retiredSnapshot = deferredOriginal
                deferredReacquisitionAuthorized = false
            }
        }
        val current = snapshot ?: return
        if (current.attachmentGeneration != attachmentGeneration || !sameAttachment(current.attachment, attachment)) return
        snapshot = current.copy(attachmentLost = true, restoration = Restoration.UNAVAILABLE)
    }

    /** The controller calls this after observed hardware changes, including physical controls. */
    @Synchronized fun observedHardware(session: DacSession, state: VolumeState, appliedGain: Float?, unduckedDb: Double?) {
        require(appliedGain == null || appliedGain.isFinite() && appliedGain in 0f..1f)
        require(unduckedDb == null || unduckedDb.isFinite())
        val current = snapshot ?: return
        if ((direct !== session && temporary !== session) || !sameAttachment(current.attachment, session.info)) return
        snapshot = current.copy(lastHardware = state, hardwareAppliedGain = appliedGain, unduckedHardwareDb = unduckedDb)
    }

    /** Adopt a queue-fenced external control change without replacing the original snapshot. */
    @Synchronized fun observePlayerBoundary(session: DacSession, state: VolumeState, externalLevel: Boolean, externalMute: Boolean) {
        val current = snapshot ?: return
        if ((direct !== session && temporary !== session) || !sameAttachment(current.attachment, session.info)) return
        val gain = current.hardwareAppliedGain?.takeIf { it > 0f }
        val base = gain?.let { state.db - 20.0 * log10(it.toDouble()) }
            ?.takeIf { it.isFinite() && current.hardwareRange?.let { r -> it in r.minDb..r.maxDb } == true }
        val level = if (base == null) current.deviceLevel else current.hardwareRange?.let { r ->
            val floor = maxOf(r.minDb, -80.0)
            if (base <= floor || r.maxDb <= floor) 0f else ((base - floor) / (r.maxDb - floor)).toFloat().coerceIn(0f, 1f)
        } ?: current.deviceLevel
        snapshot = current.copy(lastHardware = state, deviceLevel = if (externalLevel) level else current.deviceLevel,
            desiredHardwareDb = if (externalLevel) base else current.desiredHardwareDb,
            muted = if (externalMute) state.muted ?: current.muted else current.muted,
            hardwareAppliedGain = if (externalLevel) gain else current.hardwareAppliedGain,
            unduckedHardwareDb = if (externalLevel) base else current.unduckedHardwareDb)
    }

    @Synchronized fun setIntent(playerGain: Float, muted: Boolean, duck: Float) {
        require(playerGain.isFinite() && playerGain in 0f..1f && duck.isFinite() && duck in 0f..1f)
        snapshot = snapshot?.copy(playerGain = playerGain, muted = muted, duck = duck)
    }

    @Synchronized fun setDeviceIntent(level: Float, muted: Boolean) {
        require(level.isFinite() && level in 0f..1f)
        val current = snapshot ?: return
        val range = current.hardwareRange
        val desired = range?.let {
            val minimum = maxOf(it.minDb, -80.0)
            if (level == 0f) it.minDb else (minimum + (it.maxDb - minimum) * level).coerceIn(it.minDb, it.maxDb)
        }
        snapshot = current.copy(deviceLevel = level, desiredHardwareDb = desired, muted = muted)
    }

    @Synchronized fun setDeviceDbIntent(db: Double, muted: Boolean) {
        val current = checkNotNull(snapshot)
        val range = checkNotNull(current.hardwareRange)
        require(db.isFinite() && db in range.minDb..range.maxDb)
        val floor = maxOf(range.minDb, -80.0)
        val level = if (db <= floor || range.maxDb <= floor) 0f else ((db - floor) / (range.maxDb - floor)).toFloat().coerceIn(0f, 1f)
        snapshot = current.copy(deviceLevel = level, desiredHardwareDb = db, muted = muted)
    }

    @Synchronized fun setDeviceMuteIntent(muted: Boolean) {
        val current = snapshot ?: return
        snapshot = current.copy(muted = muted)
    }
    /** Preserve the observed direct state before the caller closes that exact physical leg. */
    @Synchronized fun beginTemporaryHandBack(session: DacSession, baseline: Snapshot? = null): Snapshot {
        val current = checkNotNull(snapshot) { "logical DAC volume is not bound" }
        check(direct === session && sameAttachment(current.attachment, session.info)) { "DAC attachment changed" }
        val saved = current.copy(lastHardware = session.volume?.state?.value ?: current.lastHardware,
            restoration = if (current.attachmentLost) Restoration.UNAVAILABLE else Restoration.DEFERRED)
        snapshot = saved
        val before = baseline?.takeIf { it.generation == saved.generation } ?: saved
        fallbackBaseline = FallbackBaseline(before.deviceLevel, before.playerGain, before.duck, before.muted, before.desiredHardwareDb, saved.hardwareAppliedGain)
        direct = null
        temporary = session
        return saved
    }

    /** Applied once to the Android player; mixer dB is recorded, not assumed to be calibrated. */
    @Synchronized fun androidGain(samePhysicalAttachment: Boolean, mixerDb: Float?): AndroidGain? {
        val current = snapshot ?: return null
        val same = !current.attachmentLost && samePhysicalAttachment && temporary?.usbHandBack?.value == UsbHostHandBack.Released
        val hardware = if (same) current.lastHardware else null
        val desiredDb = current.desiredHardwareDb
        val effectiveGain = current.playerGain * current.duck
        val measuredRatio = if (hardware != null && desiredDb != null && effectiveGain > 0f) {
            10.0.pow((desiredDb + 20.0 * log10(effectiveGain.toDouble()) - hardware.db) / 20.0).toFloat()
        } else null
        val baseline = fallbackBaseline
        fun relative(current: Float, previous: Float): Float = when {
            current <= 0f -> 0f
            previous > 0f -> (current / previous).coerceIn(0f, 1f)
            else -> current.coerceIn(0f, 1f)
        }
        val deviceRatio = baseline?.let { prior ->
            val oldDb = prior.desiredHardwareDb
            val nextDb = current.desiredHardwareDb
            if (oldDb != null && nextDb != null) 10.0.pow((nextDb - oldDb) / 20.0).toFloat()
            else relative(current.deviceLevel, prior.deviceLevel)
        } ?: 1f
        val fallbackDelta = effectiveGain * deviceRatio
        val softwareHeadroomLimited = fallbackDelta > 1f
        val ratio = when {
            effectiveGain == 0f -> 0f
            measuredRatio != null && measuredRatio.isFinite() -> measuredRatio.coerceIn(0f, 1f)
            same && current.hardwareAppliedGain != null && current.hardwareAppliedGain > 0f ->
                (effectiveGain / current.hardwareAppliedGain).coerceAtMost(1f)
            else -> fallbackDelta.coerceIn(0f, 1f)
        }
        // A verified retained hardware mute already owns this mute operation.
        val gain = if (current.muted && hardware?.muted != true) 0f else ratio
        val continuity = when {
            !same -> Continuity.BEST_EFFORT_OTHER_ROUTE
            hardware?.muted == true && !current.muted -> Continuity.LIMITED_HARDWARE_GAIN
            measuredRatio == null || measuredRatio > 1f -> Continuity.LIMITED_HARDWARE_GAIN
            else -> Continuity.RETAINED_HARDWARE
        }
        return AndroidGain(gain, continuity,
            mixerDb?.takeIf { it.isFinite() }, softwareHeadroomLimited)
    }

    /** Publish the physical baseline only if the same intent is still current after readback. */
    @Synchronized fun confirmNormalizedGain(session: DacSession, expected: Snapshot, state: VolumeState, targetDb: Double): Boolean {
        val current = snapshot ?: return false
        val matches = ownsForHandBack(session) && current.generation == expected.generation &&
            current.attachmentGeneration == expected.attachmentGeneration && !current.attachmentLost &&
            current.playerGain == expected.playerGain && current.duck == expected.duck && current.deviceLevel == expected.deviceLevel &&
            current.desiredHardwareDb == expected.desiredHardwareDb && current.muted == expected.muted
        if (!matches) {
            fallbackBaseline = fallbackBaseline?.copy(physicalGain = null)
            snapshot = current.copy(gainNormalization = GainNormalization.LIMITED)
            return false
        }
        fallbackBaseline = fallbackBaseline?.copy(physicalGain = 1f)
        snapshot = current.copy(lastHardware = state, hardwareAppliedGain = 1f, unduckedHardwareDb = targetDb,
            gainNormalization = GainNormalization.APPLIED)
        return true
    }

    /** Target for an optional acknowledged hardware normalization after the direct tail drains. */
    @Synchronized fun unduckTargetDb(session: DacSession): Double? {
        val current = snapshot ?: return null
        if (current.attachmentLost || (direct !== session && temporary !== session) || !sameAttachment(current.attachment, session.info)) return null
        val amount = current.hardwareAppliedGain ?: return null
        if (amount <= 0f || amount >= 1f || current.lastHardware == null) return null
        val target = current.unduckedHardwareDb ?: (current.lastHardware.db - 20.0 * log10(amount.toDouble()))
        return target.takeIf { it.isFinite() && current.hardwareRange?.let { range -> it in range.minDb..range.maxDb } == true }
    }

    /** A new direct attempt may keep the DAC level only after the same leg fully handed back. */
    @Synchronized fun reopenPolicy(attachment: DacDeviceInfo, policy: OutputPolicy, attachmentGeneration: Long = 0): OutputPolicy? {
        val current = snapshot ?: return null
        val retired = temporary ?: return null
        if (current.attachmentLost || current.attachmentGeneration != attachmentGeneration ||
            !sameAttachment(current.attachment, attachment) || !sameAttachment(retired.info, attachment) ||
            retired.usbHandBack.value != UsbHostHandBack.Released) return null
        return policy.copy(dacConfig = policy.dacConfig.copy(startupVolume = StartupVolume.Keep))
    }

    @Synchronized fun fallbackIntentChanged(): Boolean {
        val current = snapshot ?: return false
        val before = fallbackBaseline ?: return false
        val effective = current.playerGain * current.duck
        return current.deviceLevel != before.deviceLevel || current.playerGain != before.playerGain ||
            current.duck != before.duck || current.muted != before.muted ||
            (before.physicalGain == null && effective != 1f || before.physicalGain != null && before.physicalGain != effective)
    }

    /** Apply only the intent delta to the freshly observed same-DAC level. */
    @Synchronized fun reopenTargetDb(session: DacSession): Double? {
        val current = snapshot ?: return null
        val before = fallbackBaseline ?: return null
        if (current.attachmentLost || !sameAttachment(current.attachment, session.info)) return null
        val volume = session.volume ?: return null
        val actual = volume.state.value.db
        if (!actual.isFinite()) return null
        val previousGain = before.physicalGain
        val nextGain = current.playerGain * current.duck
        val gainDelta = when {
            nextGain == 0f -> 0.0
            previousGain == null || previousGain <= 0f -> return null
            previousGain == nextGain -> 0.0
            else -> 20.0 * log10((nextGain / previousGain).toDouble())
        }
        val deviceDelta = if (before.deviceLevel == current.deviceLevel) 0.0 else {
            val old = before.desiredHardwareDb ?: return null
            val desired = current.desiredHardwareDb ?: return null
            desired - old
        }
        return (actual + gainDelta + deviceDelta).takeIf { it.isFinite() }?.coerceIn(volume.range.minDb, volume.range.maxDb)
    }

    @Synchronized fun observeAppliedReopen(session: DacSession, state: VolumeState) {
        val current = checkNotNull(snapshot)
        check(sameAttachment(current.attachment, session.info))
        val effective = current.playerGain * current.duck
        val base = if (effective > 0f) state.db - 20.0 * log10(effective.toDouble()) else state.db
        snapshot = current.copy(lastHardware = state, desiredHardwareDb = base,
            hardwareAppliedGain = effective.takeIf { it > 0f }, unduckedHardwareDb = base)
    }

    /** Keep a fresh same-DAC readback when no user intent changed during fallback. */
    @Synchronized fun observeUnchangedReopen(session: DacSession) {
        val current = checkNotNull(snapshot)
        check(sameAttachment(current.attachment, session.info) && !fallbackIntentChanged())
        val state = session.volume?.state?.value ?: return
        val priorGain = current.hardwareAppliedGain?.takeIf { it > 0f }
        val base = if (priorGain != null) state.db - 20.0 * log10(priorGain.toDouble()) else state.db
        snapshot = current.copy(lastHardware = state, desiredHardwareDb = base,
            muted = state.muted ?: current.muted, unduckedHardwareDb = base)
    }

    /** At true end, restore only under the original exclusive session's own hand-back. */
    @Synchronized fun end(policy: HandBack): Restoration {
        val current = snapshot ?: return Restoration.UNAVAILABLE
        val result = when {
            policy == HandBack.KEEP -> Restoration.COMPLETE
            !current.attachmentLost && direct != null && direct === originalSession && temporary == null -> Restoration.OWNED_SESSION
            else -> Restoration.DEFERRED
        }
        snapshot = current.copy(restoration = result)
        return result
    }

    /** Retires only the visit that requested it; a later DAC binding stays active. */
    @Synchronized fun finish(expectedGeneration: Long, policy: HandBack): Restoration {
        val current = snapshot ?: return Restoration.UNAVAILABLE
        if (current.generation != expectedGeneration) return Restoration.UNAVAILABLE
        val result = end(policy)
        if (result == Restoration.DEFERRED && policy == HandBack.RESTORE_ORIGINAL && !current.attachmentLost &&
            current.originalControlFence != null && temporary?.usbHandBack?.value == UsbHostHandBack.Released) {
            deferredOriginal = snapshot
            deferredHandBack = temporary?.usbHandBack
            deferredReacquisitionAuthorized = false
        }
        retiredSnapshot = snapshot
        snapshot = null
        direct = null
        temporary = null
        fallbackBaseline = null
        originalSession = null
        return result
    }

    /** Publish completion only after control readback and actual host retirement. */
    @Synchronized fun finishOriginal(expectedGeneration: Long, result: dev.usbdac.PlayerControlRestoration?,
        hostRetired: Boolean): Restoration {
        val current = snapshot ?: return Restoration.UNAVAILABLE
        if (current.generation != expectedGeneration) return Restoration.UNAVAILABLE
        val status = when {
            !hostRetired -> Restoration.UNRESOLVED
            current.attachmentLost && result == null -> Restoration.UNAVAILABLE
            result == null -> Restoration.DEFERRED
            result.allAcknowledged -> Restoration.COMPLETE
            else -> Restoration.UNAVAILABLE
        }
        retiredSnapshot = current.copy(restoration = status, originalRestoration = result)
        snapshot = null; direct = null; temporary = null; fallbackBaseline = null; originalSession = null
        return status
    }

    @Synchronized fun lastRetired(): Snapshot? = retiredSnapshot

    private fun sameAttachment(first: DacDeviceInfo, second: DacDeviceInfo): Boolean =
        (first.device === second.device || first.device == second.device) &&
            first.device.deviceId == second.device.deviceId && first.deviceName == second.deviceName &&
            first.vendorId == second.vendorId && first.productId == second.productId
}
