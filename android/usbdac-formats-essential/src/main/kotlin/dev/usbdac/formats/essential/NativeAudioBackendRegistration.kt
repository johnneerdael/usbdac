package dev.usbdac.formats.essential

import androidx.media3.common.util.UnstableApi
import dev.usbdac.media3.NativePcmNumericKind
import dev.usbdac.sourceio.OwnedLocalInputLease
import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer

/** An optional backend is adopted by the existing router/renderer, never installed as a second player. */
@UnstableApi
interface NativeAudioBackendRegistration {
    val id: String
    val requiresOrderedPreparation: Boolean get() = false
    /** Pure bounded prefix recognition. It must not open a source, decoder or output. */
    fun recognizes(prefix: ByteArray): Boolean
    /** A backend may ask for more bytes on the same local owner, within the shared sniff bound. */
    fun probe(prefix: ByteArray): NativeBackendProbe = if (recognizes(prefix)) NativeBackendProbe.CANDIDATE else NativeBackendProbe.NOT_CANDIDATE
    /** Structural-only inspection may retain a borrowed lease, but must not create a decoder. */
    fun inspect(request: NativeBackendRequest): NativeBackendInspection? = null
    /** Called only on the preparation worker with the existing authorized main owner. */
    fun prepare(request: NativeBackendRequest): PreparedNativeAudioInput
}

@UnstableApi
interface NativeBackendInspection : Closeable {
    fun commit(): PreparedNativeAudioInput
}

/** Host-owned bytes for an optional playback backend; no pathname or native URL is exposed. */
@UnstableApi
interface NativeHostInput {
    /** -1 is EOF; other nonpositive values are invalid for a nonempty read. */
    fun read(destination: ByteArray, offset: Int, count: Int): Int
    fun position(): Long
    /** -1 denotes an unknown length. */
    fun size(): Long
    fun access(): NativeHostAccess
    fun seek(position: Long)
    fun isCancelled(): Boolean
}

@UnstableApi
enum class NativeHostAccess { SEQUENTIAL_ONLY, REOPENABLE_UNVERIFIED, STABLE_POSITIONAL }

/** Optional streaming preparation. Byte reads are available only after source selection commits. */
@UnstableApi
interface NativeHostBackendRegistration {
    /** Additional source prefix needed for a positive decision; capped and replayed by the host. */
    fun requiredPrefixBytes(prefix: ByteArray): Int = prefix.size
    fun prepareHost(request: NativeHostBackendRequest): PreparedNativeAudioInput
}

@UnstableApi
class NativeHostBackendRequest(val associationKey: String?, val attemptToken: String, prefix: ByteArray, val input: NativeHostInput,
    val retirementRegistry: dev.usbdac.player.PlaybackRetirementRegistry? = null) {
    private val saved = prefix.copyOf()
    init { require((associationKey == null || associationKey.isNotBlank() && associationKey.length <= 256) && attemptToken.isNotBlank() && attemptToken.length <= 128 && saved.size <= 1048576) }
    fun prefix(): ByteArray = saved.copyOf()
}

/** Optional, bounded signatures on the existing authorized positional source only. */
@UnstableApi
interface NativeFixedProbeBackend {
    fun fixedProbeWindows(prefix: ByteArray): List<NativeProbeWindow>
    fun classifyFixedProbe(results: List<NativeProbeResult>): NativeBackendProbe
}

@UnstableApi
data class NativeProbeWindow(val offset: Long, val length: Int) {
    init { require(offset >= 0 && length in 1..64 && offset <= Long.MAX_VALUE - length) }
}

@UnstableApi
enum class NativeProbeStatus { BYTES, ABSENT_SHORT, UNAVAILABLE_NONSEEKABLE }

@UnstableApi
class NativeProbeResult(val window: NativeProbeWindow, val status: NativeProbeStatus, bytes: ByteArray? = null) {
    private val data = bytes?.copyOf()
    init { require(if (status == NativeProbeStatus.BYTES) data?.size == window.length else data == null) }
    fun bytes(): ByteArray? = data?.copyOf()
}

@UnstableApi
enum class NativeBackendProbe { NOT_CANDIDATE, NEED_UP_TO_1084, CANDIDATE }

@UnstableApi
sealed interface NativeBackendLength {
    data class ExactKnown(val frames: Long) : NativeBackendLength { init { require(frames > 0) } }
    data class RenderBounded(val maxFrames: Long, val estimatedDurationUs: Long? = null) : NativeBackendLength {
        init { require(maxFrames > 0 && (estimatedDurationUs == null || estimatedDurationUs >= 0)) }
    }
}

@UnstableApi
data class NativeSeekResult(val epoch: Long, val actualFrame: Long, val atEnd: Boolean, val method: String) {
    init { require(epoch >= 0 && actualFrame >= 0 && method.isNotBlank() && method.length <= 64) }
}

/** Only bounded late data IO/integrity may drain already verified queued PCM. */
@UnstableApi
open class NativeBackendFailure(val reason: String, val preserveVerifiedPrefix: Boolean) : IOException("Native backend $reason")

/** Player binding uses this to defer scoped backend cleanup until actual source retirement. */
@UnstableApi
interface NativePeriodLifetime {
    fun acquire(): Boolean
    fun retired()
    /** Registered synchronously at createPeriod in the configured Player's queue order. */
    fun registerPreparation(): NativePreparationClaim? = null
    fun registerPreparation(owner: dev.usbdac.media3.NativePcmOccurrence): NativePreparationClaim? = registerPreparation()
    fun preparationEvidence(): dev.usbdac.media3.NativePreparationEvidenceSource? = null
}

@UnstableApi
interface NativePreparationClaim {
    /** A worker may wait until capacity or cancellation; capacity itself has no timeout. */
    fun await(cancelled: () -> Boolean): Boolean
    /** Must be called before starting a potentially blocking owner open. */
    fun beginOpen(): Boolean
    /** Called only after the actual host input open succeeds. */
    fun opened() = Unit
    /** Cancellation frees only a claim which has not begun opening. */
    fun cancel()
    /** Called only after actual root retirement. */
    fun retired()
}

@UnstableApi
class NativeBackendRequest(val associationKey: String?, val attemptToken: String,
    val input: OwnedLocalInputLease, val retirementRegistry: dev.usbdac.player.PlaybackRetirementRegistry? = null, val cancelled: () -> Boolean) {
    init { require((associationKey == null || (associationKey.isNotBlank() && associationKey.length <= 256)) && attemptToken.isNotBlank() && attemptToken.length <= 128) }
}

@UnstableApi
class NativeBackendDescriptor(val backendId: String, val codec: String, val sourceMime: String,
    val sampleRate: Int, val channels: Int, val validBits: Int, val totalFrames: Long,
    val numericKind: NativePcmNumericKind, val floatNormExp: Int?, val normalizationApplied: Boolean,
    val fidelity: String, val layoutEvidence: String, val nativeMode: Int, channelIdentities: List<Int>, val associationId: String? = null,
    val length: NativeBackendLength = NativeBackendLength.ExactKnown(totalFrames), val origin: String = "WAVPACK",
    val sourcePrecisionBits: Int? = validBits, val engineVersion: String? = null, val settingsIdentity: String? = null,
    val seekMethod: String = "NATIVE_GROUP", val requiresActivation: Boolean = false,
    val sourceTracks: Int? = null, val sourceSampleCount: Int? = null, val sourceTitle: String? = null,
    val drainRole: dev.usbdac.media3.NativeDrainRole = dev.usbdac.media3.NativeDrainRole.NONE,
    val pcmLayout: dev.usbdac.media3.PcmLayoutDescriptor? = null,
    val deferredFormat: Boolean = false) {
    internal var originalPrecisionProvenance: dev.usbdac.media3.OriginalPcmPrecisionProvenance? = null
        private set
    internal fun markOriginalIntegerPrecision(): NativeBackendDescriptor = apply {
        require(sourcePrecisionBits != null); originalPrecisionProvenance = dev.usbdac.media3.OriginalPcmPrecisionProvenance.SOURCE_HEADER_INTEGER
    }
    val channelIdentities: List<Int> = java.util.Collections.unmodifiableList(channelIdentities.toList())
    init {
        require(backendId.isNotBlank() && backendId.length <= 128 && codec.isNotBlank() && codec.length <= 64 &&
            sourceMime.isNotBlank() && sourceMime.length <= 128 &&
            (if (deferredFormat) sampleRate in 0..384000 && channels in 0..8 && pcmLayout == null
             else if (origin == "ORIGINAL_DSD") sampleRate in 1..12288000 && channels in 1..8 && pcmLayout == null
             else sampleRate in 1..384000 && (channels in 1..2 && pcmLayout == null ||
                 channels in 1..(if (pcmLayout?.evidence == dev.usbdac.media3.PcmLayoutEvidence.EAC3_PRESENTATION) 16 else 8) && pcmLayout?.orderedChannels?.size == channels)) &&
            validBits in 1..32 && fidelity.length <= 128 && layoutEvidence.length <= 128)
        require(when (length) { is NativeBackendLength.ExactKnown -> totalFrames == length.frames; is NativeBackendLength.RenderBounded -> totalFrames == androidx.media3.common.C.TIME_UNSET })
        require(origin.isNotBlank() && origin.length <= 64 && (sourcePrecisionBits == null || sourcePrecisionBits in 1..32) &&
            (engineVersion == null || engineVersion.length <= 128) && (settingsIdentity == null || settingsIdentity.length <= 128) && seekMethod.length <= 64)
        require((sourceTracks == null || sourceTracks in 1..64) && (sourceSampleCount == null || sourceSampleCount in 0..256) && (sourceTitle == null || sourceTitle.length <= 64))
        require(numericKind == NativePcmNumericKind.IEEE_FLOAT32 || floatNormExp == null)
        require(when (drainRole) {
            dev.usbdac.media3.NativeDrainRole.NONE -> true
            dev.usbdac.media3.NativeDrainRole.VERIFIED_INTEGER_PREDECESSOR -> numericKind == NativePcmNumericKind.SIGNED_MSB_INT32 && length is NativeBackendLength.ExactKnown
            dev.usbdac.media3.NativeDrainRole.DEFERRED_PLAIN_TRACKER -> numericKind == NativePcmNumericKind.IEEE_FLOAT32 && length is NativeBackendLength.RenderBounded && requiresActivation
        })
        require(origin != "WAVPACK" || numericKind != NativePcmNumericKind.IEEE_FLOAT32 || floatNormExp != null)
        require(!normalizationApplied)
        require((if (deferredFormat) channelIdentities.isEmpty() && sourcePrecisionBits == null && requiresActivation && length is NativeBackendLength.RenderBounded
            else if (origin == "ORIGINAL_DSD") channelIdentities.isEmpty() && sourcePrecisionBits == null && drainRole == dev.usbdac.media3.NativeDrainRole.NONE
            else pcmLayout == null && channelIdentities.size == channels || pcmLayout != null && channelIdentities.isEmpty()) && channelIdentities.all { it in 0..255 })
        require(pcmLayout == null || pcmLayout.evidence in setOf(dev.usbdac.media3.PcmLayoutEvidence.WAVE_HEADER, dev.usbdac.media3.PcmLayoutEvidence.CAF_HEADER, dev.usbdac.media3.PcmLayoutEvidence.DECODER_CHANNEL_LAYOUT, dev.usbdac.media3.PcmLayoutEvidence.TRUSTED_CALLER))
        require(associationId == null || associationId.matches(Regex("[A-Za-z0-9._:-]{1,128}")))
    }
}

/** A confirmed decoded frame and its segment-local source clock. */
@UnstableApi
data class NativeDynamicPcmBlock(val descriptor: NativeBackendDescriptor, val block: NativeNormalizedBlock,
    val presentationTimeUs: Long, val endTimeUs: Long,
    val originObligation: dev.usbdac.player.Eac3OwnedOrigin.Obligation? = null) {
    init {
        require(!descriptor.deferredFormat && descriptor.pcmLayout != null && descriptor.pcmLayout.descriptorRevision == block.layoutRevision &&
            descriptor.numericKind == block.numericKind && descriptor.channels == block.channels && presentationTimeUs >= 0 && endTimeUs > presentationTimeUs)
    }
}

/** Source owners retain their decoder across format controls and provide media-time seeking. */
@UnstableApi
interface DeferredNativeAudioInput : PreparedNativeAudioInput {
    fun nextDynamic(): NativeDynamicPcmBlock?
    fun seekDynamic(positionUs: Long, nextEpoch: Long): NativeDynamicSeekResult
}

@UnstableApi
data class NativeDynamicSeekResult(val epoch: Long, val positionUs: Long, val atEnd: Boolean, val method: String, val alignmentRate: Int = 0) {
    init { require(epoch >= 0 && positionUs >= 0 && alignmentRate in 0..384000 && method.isNotBlank() && method.length <= 64) }
}

@UnstableApi
sealed interface NativeSpanProof {
    val start: Long
    val frames: Int
    data class VerifiedCodingGroup(override val start: Long, override val frames: Int) : NativeSpanProof
    data class RenderedEngineSpan(override val start: Long, override val frames: Int) : NativeSpanProof
}

/** Read-only, bounded owned PCM bytes; the bridge stage may be reused only after this copy. */
@UnstableApi
class NativeNormalizedBlock(val epoch: Long, val sourceFrameStart: Long, val frameCount: Int,
    val numericKind: NativePcmNumericKind, bytes: ByteArray, val channels: Int, val span: NativeSpanProof, val layoutRevision: Long? = null,
    val dsdConversionSpan: dev.usbdac.media3.DsdConversionSpanIdentity? = null) {
    constructor(epoch: Long, sourceFrameStart: Long, frameCount: Int, numericKind: NativePcmNumericKind, bytes: ByteArray,
        channels: Int, verifiedGroupStart: Long, verifiedGroupFrames: Int) : this(epoch, sourceFrameStart, frameCount,
        numericKind, bytes, channels, NativeSpanProof.VerifiedCodingGroup(verifiedGroupStart, verifiedGroupFrames))
    private val owned = bytes.copyOf()
    init {
        require(epoch >= 0 && sourceFrameStart >= 0 && frameCount > 0 &&
            (channels in 1..2 && layoutRevision == null || channels in 1..16 && layoutRevision != null && layoutRevision >= 0) &&
            owned.size <= 65536 && owned.size.toLong() == frameCount.toLong() * channels * 4 &&
            (dsdConversionSpan == null || (epoch < Long.MAX_VALUE && dsdConversionSpan.sourceEpoch == epoch + 1)) &&
            span.start >= 0 && span.frames > 0 && sourceFrameStart >= span.start &&
            sourceFrameStart - span.start <= span.frames.toLong() - frameCount)
    }
    fun bytes(): ByteBuffer = ByteBuffer.wrap(owned).asReadOnlyBuffer()
}

@UnstableApi
interface PreparedNativeAudioInput : Closeable {
    val descriptor: NativeBackendDescriptor
    /** Null only after verified end of the requested interval. */
    fun next(): NativeNormalizedBlock?
    /** Serialized with next; returns only after the new epoch is active. */
    fun seek(targetFrame: Long, nextEpoch: Long): NativeSeekResult
    /** Delayed engines open only after the renderer's exact activation authorization. */
    fun activate() = Unit
    fun activationEvidence(): String? = null
    /** Retire only the native context after its current call returns; roots stay leased. */
    fun retireDecoder()
    /** Recreate only over the retained, revalidated roots after retirement. */
    fun reprepare()
    /** True cancellation, never used for a reusable seek. */
    fun cancel()
}

/** Exclusive original-DSD source; only the media-period loader calls the read method. */
@UnstableApi
interface PreparedDsdAudioInput : PreparedNativeAudioInput {
    val dsdDescriptor: dev.usbdac.media3.DsdStreamDescriptor
    fun nextDsdBlock(): dev.usbdac.media3.DsdStreamBlock?
}
