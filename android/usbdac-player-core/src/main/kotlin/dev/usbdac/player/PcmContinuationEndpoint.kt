@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.usbdac.player

import androidx.annotation.RestrictTo
import androidx.media3.exoplayer.audio.AudioSink
import dev.usbdac.PcmOutput
import dev.usbdac.WriteFormat
import dev.usbdac.media3.NativePcmOccurrence
import dev.usbdac.media3.PcmLayoutDescriptor
import dev.usbdac.media3.PcmNumericDescriptor

/** Immutable identity and current-authority check for one routed Player occurrence. */
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
public class PcmEndpointBinding(
    val playerToken: Any, val visitToken: Any, val sourceToken: Any,
    val period: androidx.media3.exoplayer.source.MediaSource.MediaPeriodId,
    val seekGeneration: Long, val configurationRevision: Long, val policyRevision: Long,
    val leaseRevision: Long, private val preparation: (() -> Boolean)? = null,
    private val current: () -> Boolean,
) {
    public constructor(playerToken: Any, visitToken: Any, sourceToken: Any,
        period: androidx.media3.exoplayer.source.MediaSource.MediaPeriodId, seekGeneration: Long,
        configurationRevision: Long, policyRevision: Long, leaseRevision: Long, current: () -> Boolean) :
        this(playerToken, visitToken, sourceToken, period, seekGeneration, configurationRevision, policyRevision, leaseRevision, null, current)
    init { require(seekGeneration >= 0 && configurationRevision >= 0 && policyRevision >= 0 && leaseRevision >= 0) }
    public fun isCurrent(): Boolean = current()
    public fun isPreparationCurrent(): Boolean = preparation?.invoke() ?: current()
}

@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
public enum class PcmEndpointTrimAuthority { SINK, ALREADY_APPLIED_BY_SOURCE, NONE }

@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
public data class PcmTargetNumericDescriptor(
    val floatingPoint: Boolean,
    val storageBits: Int,
    val provenValidBits: Int?,
) {
    init {
        require(storageBits in 8..32 && storageBits % 8 == 0)
        require(if (floatingPoint) storageBits == 32 && provenValidBits == null
            else provenValidBits == null || provenValidBits in 1..storageBits)
    }
}

/** Target geometry and global transform time; producer evidence remains separate. */
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
public data class PcmTargetContract(
    val format: WriteFormat,
    val processedLayout: PcmLayoutDescriptor?,
    val sourceNumeric: PcmNumericDescriptor?,
    val targetNumeric: PcmTargetNumericDescriptor,
    val anchorUs: Long,
    val globalGeneratedFrame: Long,
    val trimAuthority: PcmEndpointTrimAuthority,
    val occurrence: NativePcmOccurrence?,
) { init { require(globalGeneratedFrame >= 0 && format.sampleRate > 0 && format.channels > 0) } }

@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
public interface PcmTargetPreparation

/** Produced only after the exact predecessor's host release is observed. */
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
public class PlayerPhysicalRetirement internal constructor(private val released: () -> Boolean) {
    public fun isReleased(): Boolean = released()
}

@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
public enum class PlayerAndroidRetirementState { PENDING, RELEASED, UNRESOLVED }

@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
public fun interface PlayerAndroidRetirement { public fun status(): PlayerAndroidRetirementState }

@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
public data class PcmEndpointIntent(val playing: Boolean, val gain: Float, val revision: Long) {
    init { require(gain.isFinite() && gain in 0f..1f && revision >= 0) }
}

@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
public data class PcmTargetEvidence(val outputEpoch: Long, val routeObserved: Boolean, val physicalFormat: WriteFormat? = null,
    val actualOutput: ConfiguredActualOutput? = null, val physicalDomain: ConfiguredFrameDomain? = null,
    val playbackHeadObserved: Boolean = false) {
    init { require(outputEpoch >= 0) }
}

@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
public class BoundPcmTarget(override val output: PcmOutput, override val format: WriteFormat,
    public val evidence: PcmTargetEvidence, private val current: () -> Boolean,
    private val prepare: (java.nio.ByteBuffer, dev.usbdac.PlayerPcmGeneratedBlock) -> Unit,
    private val receipt: () -> dev.usbdac.PlayerPcmWriteReceipt?,
) : dev.usbdac.PlayerPcmContinuationTarget {
    override fun isCurrent(): Boolean = current()
    override fun prepareWrite(buffer: java.nio.ByteBuffer, block: dev.usbdac.PlayerPcmGeneratedBlock) = prepare(buffer, block)
    override fun lastWriteReceipt(): dev.usbdac.PlayerPcmWriteReceipt? = receipt()
}

@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
public fun interface PcmContinuationEndpointFactory { public fun create(binding: PcmEndpointBinding): PcmContinuationEndpoint }

@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
public interface PcmContinuationEndpoint : AutoCloseable {
    public val audioSink: AudioSink
    public fun prepareTarget(contract: PcmTargetContract): PcmTargetPreparation
    public fun commitTarget(prepared: PcmTargetPreparation, usbReleased: PlayerPhysicalRetirement): BoundPcmTarget
    public fun setIntent(intent: PcmEndpointIntent)
    public fun currentEvidence(): PcmTargetEvidence? = null
    public fun captureSignalFacts(visit: Long, selectionRevision: Long): ConfiguredSignalPhysicalFacts? = null
    public fun retirement(): PlayerAndroidRetirement
}

@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
public interface ConfiguredPcmContinuationEndpointProvider {
    public fun pcmEndpointFactory(): PcmContinuationEndpointFactory
}

/** Router-issued authority follows the logical renderer slot across physical USB retirement. */
internal class PcmPlaybackBinding(
    val player: Any,
    val visit: Any,
    val source: Any,
    val period: androidx.media3.exoplayer.source.MediaSource.MediaPeriodId,
    val leaseToken: Long,
    val seekGeneration: Long,
    val configurationRevision: Long,
    val policyRevision: Long,
    val nativeOccurrence: () -> NativePcmOccurrence?,
    private val onNativeOccurrenceAdmitted: (NativePcmOccurrence) -> Unit,
    val systemAndroidAllowed: () -> Boolean,
    private val reserveResource: () -> Boolean,
    private val releaseResource: () -> Unit,
    private val current: () -> Boolean,
) {
    private var invalid = false
    private var handoffSequence = 0L
    private var admittedOccurrence: NativePcmOccurrence? = null
    fun currentNativeOccurrence(): NativePcmOccurrence? = synchronized(this) { admittedOccurrence } ?: nativeOccurrence()
    fun admitNativeOccurrence(occurrence: NativePcmOccurrence): Boolean {
        val expected = synchronized(this) { admittedOccurrence } ?: nativeOccurrence() ?: return false
        if (expected.observerToken != occurrence.observerToken || expected.occurrenceToken != occurrence.occurrenceToken ||
            expected.queueOccurrenceToken != occurrence.queueOccurrenceToken || expected.periodId != occurrence.periodId ||
            expected.seekGeneration != occurrence.seekGeneration || expected.descriptorRevision != occurrence.descriptorRevision) return false
        synchronized(this) {
            if (invalid) return false
            if (admittedOccurrence == null) admittedOccurrence = occurrence
        }
        onNativeOccurrenceAdmitted(occurrence)
        return true
    }
    @Synchronized fun invalidate() { invalid = true }
    fun reservePhysicalResource(): PcmLeaseResource? =
        if (isCurrent() && reserveResource()) PcmLeaseResource(releaseResource) else null
    fun isCurrent(): Boolean = synchronized(this) { !invalid } && current()
    fun beginHandoff(policyRevision: Long, policyCurrent: () -> Boolean): PcmEndpointBinding {
        check(isCurrent() && policyRevision >= 0 && policyCurrent())
        val sequence = synchronized(this) {
            check(!invalid)
            Math.addExact(handoffSequence, 1L).also { handoffSequence = it }
        }
        return PcmEndpointBinding(player, visit, source, period, seekGeneration, configurationRevision,
            policyRevision, leaseToken) {
            synchronized(this) { !invalid && handoffSequence == sequence } && current() && policyCurrent()
        }
    }
}

internal interface PcmPlaybackBindingSink {
    fun bindPcmPlayback(binding: PcmPlaybackBinding?)
}

@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
public interface ConfiguredPcmBridgeBinding {
    public fun bindPcmBridge(bridge: DigitalOutputLeaseBridge, onUnavailable: () -> Unit,
        onTerminalFailure: (String) -> Unit)
}

/** Keeps the originating SinkLease occupied until this exact endpoint has retired. */
internal class PcmLeaseResource(private val release: () -> Unit) {
    private val completed = java.util.concurrent.atomic.AtomicBoolean(false)
    fun after(retirement: PlayerAndroidRetirement): PlayerAndroidRetirement = PlayerAndroidRetirement {
        retirement.status().also { state ->
            if (state == PlayerAndroidRetirementState.RELEASED && completed.compareAndSet(false, true)) release()
        }
    }
}

/** Scope issued from the actual router slot/stream and the exact writable SinkLease token. */
internal class RouterPcmOriginDeliveryScope(private val binding: PcmPlaybackBinding) : dev.usbdac.media3.PlayerPcmOriginDeliveryScope {
    private var ledgerEpoch: Long? = null
    @Synchronized override fun admits(occurrence: NativePcmOccurrence, ledgerEpoch: Long, configurationRevision: Long): Boolean {
        if (!binding.isCurrent() || ledgerEpoch < 0 || configurationRevision != occurrence.descriptorRevision) return false
        if (binding.period != occurrence.periodId || !binding.admitNativeOccurrence(occurrence)) return false
        val prior = this.ledgerEpoch
        if (prior != null && prior != ledgerEpoch) return false
        this.ledgerEpoch = ledgerEpoch
        return true
    }
}
