package dev.usbdac.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.drm.DrmSession
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import android.media.MediaCrypto

/** Playback-thread evidence for one platform codec and the session that feeds it. */
@OptIn(UnstableApi::class)
internal class PlatformDrmOutput(private val policy: PlatformWidevinePcmPolicy = PlatformWidevinePcmPolicy()) {
    private var configuredPolicy: ConfiguredProtectedPcmPolicy? = null
    private var retirement: PlaybackRetirementRegistry? = null
    internal fun bindRetirement(registry: PlaybackRetirementRegistry) { retirement = registry }
    private var actualCodec: MediaCodecAdapter? = null
    private var codecEpoch = 0L
    internal fun setConfiguredPolicy(value: ConfiguredProtectedPcmPolicy) { configuredPolicy = value }
    fun requiresReadAuthority(): Boolean = configuredPolicy != null
    private data class Input(val format: Format, val session: DrmSession?, val period: MediaSource.MediaPeriodId,
        val declaredProtected: Boolean, val normalOnly: Boolean)
    private var input: Input? = null
    private var codecInput: Input? = null
    private var outputInput: Input? = null
    private var codecLive = false
    private var ambiguous = false
    private var codecProtected = false
    private data class CodecCandidate(val source: Input, val crypto: MediaCrypto, val configuration: MediaCodecAdapter.Configuration)
    private var codecCandidate: CodecCandidate? = null
    private var configuredCrypto: MediaCrypto? = null

    fun onInput(holder: FormatHolder, period: MediaSource.MediaPeriodId, declaredProtected: Boolean, normalOnly: Boolean) {
        val format = holder.format ?: run { clear(); return }
        val next = Input(format, holder.drmSession, period, declaredProtected, normalOnly)
        if (codecLive && input != next) ambiguous = true
        if (codecLive && (normalOnly || declaredProtected || next.session != null || format.drmInitData != null || format.cryptoType != C.CRYPTO_TYPE_NONE)) codecProtected = true
        input = next
    }

    fun onCodecConfiguration(format: Format, period: MediaSource.MediaPeriodId, configuration: MediaCodecAdapter.Configuration) {
        val source = input
        val crypto = configuration.crypto
        codecCandidate = if (source != null && source.format == format && source.period == period && source.session != null &&
            configuration.format == format && crypto != null) CodecCandidate(source, crypto, configuration) else null
    }

    fun onCodecInitialized(configuration: MediaCodecAdapter.Configuration) {
        codecLive = true
        codecEpoch = Math.addExact(codecEpoch, 1)
        actualCodec = null
        val candidate = codecCandidate
        codecInput = candidate?.takeIf { it.configuration === configuration && it.source === input && it.crypto === configuration.crypto }?.source
        configuredCrypto = candidate?.takeIf { codecInput != null }?.crypto
        codecCandidate = null
        outputInput = null
        ambiguous = false
        val source = input
        codecProtected = source != null && (source.normalOnly || source.declaredProtected || source.session != null || source.format.drmInitData != null || source.format.cryptoType != C.CRYPTO_TYPE_NONE)
    }

    fun onOutputFormat(format: Format, period: MediaSource.MediaPeriodId) {
        val source = codecInput
        outputInput = source?.takeIf { !ambiguous && it.format == format && it.period == period }
    }

    fun isProtectedOutput(): Boolean {
        if (ambiguous && codecProtected) return true
        val candidate = outputInput
        if (candidate == null) {
            val source = input
            return codecProtected || source != null && (source.normalOnly || source.declaredProtected || source.session != null || source.format.drmInitData != null || source.format.cryptoType != C.CRYPTO_TYPE_NONE)
        }
        return candidate.normalOnly || candidate.declaredProtected || candidate.session != null || candidate.format.drmInitData != null || candidate.format.cryptoType != C.CRYPTO_TYPE_NONE
    }

    /** Recheck the actual session for each direct write. */
    fun permitsDirectPcm(format: Format, period: MediaSource.MediaPeriodId): Boolean {
        val candidate = outputInput ?: return false
        val session = candidate.session ?: return false
        val mime = candidate.format.sampleMimeType ?: return false
        if (candidate.normalOnly || mime !in policy.directAudioMimeTypes || !codecLive || configuredCrypto == null || ambiguous || candidate.format != format || candidate.period != period ||
            session.schemeUuid != C.WIDEVINE_UUID || session.state != DrmSession.STATE_OPENED_WITH_KEYS || session.error != null) return false
        return try { !session.requiresSecureDecoder(mime) } catch (_: RuntimeException) { false }
    }

    /** Configured-only permit for a live, selected, readable codec output buffer. */
    fun permitsConfiguredPcm(format: Format, period: MediaSource.MediaPeriodId, codec: MediaCodecAdapter?, buffer: java.nio.ByteBuffer?,
        layout: PlatformProducerLayout?, selected: Boolean, decodeOnly: Boolean): Boolean {
        val configured = configuredPolicy ?: return permitsDirectPcm(format, period)
        if (configured.eligibility == ProtectedPcmEligibility.ANDROID_ONLY || codec == null || buffer == null || !buffer.isDirect ||
            !buffer.hasRemaining() || runCatching { buffer.get(buffer.position()); false }.getOrDefault(true) || decodeOnly || !selected ||
            layout == null || layout.sampleRate <= 0 || layout.channelCount <= 0 || layout.positions.size != layout.channelCount ||
            layout.pcmEncoding !in setOf(C.ENCODING_PCM_16BIT, C.ENCODING_PCM_24BIT, C.ENCODING_PCM_32BIT, C.ENCODING_PCM_FLOAT)) return false
        val candidate = outputInput ?: return false
        val session = candidate.session ?: return false
        val mime = candidate.format.sampleMimeType ?: return false
        if (!mime.startsWith("audio/") || configured.eligibility == ProtectedPcmEligibility.MIME_RESTRICTED && mime !in configured.restrictedMimeTypes ||
            candidate.normalOnly || !codecLive || configuredCrypto == null || ambiguous || candidate.format != format || candidate.period != period ||
            session.state != DrmSession.STATE_OPENED_WITH_KEYS || session.error != null) return false
        val prior = actualCodec
        if (prior != null && prior !== codec) return false
        return try {
            if (session.requiresSecureDecoder(mime)) false else { actualCodec = codec; true }
        } catch (_: RuntimeException) { false }
    }

    fun readAuthority(format: Format, period: MediaSource.MediaPeriodId, codec: MediaCodecAdapter?, buffer: java.nio.ByteBuffer?,
        layout: PlatformProducerLayout?, selected: PlatformDrmSelectedVisitTracker.Selected?,
        binding: PlatformDrmSelectedVisitTracker.StreamBinding?, sourceCurrent: () -> Boolean,
        selectionCurrent: () -> Boolean, layoutCurrent: () -> Boolean): PlatformDrmReadAuthority? {
        if (configuredPolicy == null || codec == null || buffer == null || layout == null || selected == null || binding == null ||
            !permitsConfiguredPcm(format, period, codec, buffer, layout, true, false)) return null
        val input = outputInput ?: return null
        val session = input.session ?: return null
        val mime = input.format.sampleMimeType ?: return null
        val epoch = codecEpoch
        val looper = android.os.Looper.myLooper() ?: return null
        val registry = retirement ?: return null
        val sessionCurrent = {
            session.state == DrmSession.STATE_OPENED_WITH_KEYS && session.error == null &&
                runCatching { !session.requiresSecureDecoder(mime) }.getOrDefault(false)
        }
        return PlatformDrmReadAuthority(buffer, buffer.position(), buffer.limit(), period, binding, selected.visitId, selected.revision, layout,
            session, android.os.Handler(looper), registry, sourceCurrent, sessionCurrent) {
            codecLive && codecEpoch == epoch && actualCodec === codec && outputInput === input && !ambiguous &&
                configuredCrypto != null && sourceCurrent() && selectionCurrent() && layoutCurrent() && sessionCurrent()
        }
    }

    fun reportTrust(format: Format, period: MediaSource.MediaPeriodId): PlatformDrmTrust {
        val candidate = outputInput ?: return PlatformDrmTrust.UNKNOWN
        val session = candidate.session ?: return PlatformDrmTrust.UNKNOWN
        val mime = candidate.format.sampleMimeType ?: return PlatformDrmTrust.UNKNOWN
        if (!codecLive || ambiguous || candidate.format != format || candidate.period != period ||
            session.state != DrmSession.STATE_OPENED_WITH_KEYS || session.error != null) return PlatformDrmTrust.UNKNOWN
        return try {
            if (session.requiresSecureDecoder(mime)) PlatformDrmTrust.SECURE_DECODER_REQUIRED
            else if (configuredPolicy != null && actualCodec == null) PlatformDrmTrust.UNKNOWN else PlatformDrmTrust.CLEAR_PCM
        } catch (_: RuntimeException) { PlatformDrmTrust.UNKNOWN }
    }
    fun scheme(): String = outputInput?.session?.schemeUuid?.toString() ?: "unknown"
    fun hasDrmEvidence(): Boolean {
        val candidate = outputInput ?: return false
        return candidate.session != null || candidate.format.drmInitData != null || candidate.format.cryptoType != C.CRYPTO_TYPE_NONE
    }
    fun currentSession(period: MediaSource.MediaPeriodId): DrmSession? = input?.takeIf { it.period == period }?.session
    fun currentInputFormat(period: MediaSource.MediaPeriodId): Format? = input?.takeIf { it.period == period }?.format

    fun onCodecReleased() { codecEpoch = Math.addExact(codecEpoch, 1); codecLive = false; codecInput = null; outputInput = null; codecCandidate = null; configuredCrypto = null; actualCodec = null; ambiguous = false; codecProtected = false }
    fun clear() { input = null; onCodecReleased() }
}

/** Exact readable codec buffer provenance; only the renderer can issue it. */
internal class PlatformDrmReadAuthority internal constructor(private val original: java.nio.ByteBuffer,
    val initialPosition: Int, val initialLimit: Int, val period: MediaSource.MediaPeriodId,
    val binding: PlatformDrmSelectedVisitTracker.StreamBinding, val visitId: Long, val selectionRevision: Long,
    val layout: PlatformProducerLayout, private val session: DrmSession, private val handler: android.os.Handler,
    private val retirement: PlaybackRetirementRegistry, private val sourceCurrent: () -> Boolean,
    private val sessionCurrent: () -> Boolean, private val live: () -> Boolean) {
    fun canCopy(buffer: java.nio.ByteBuffer): Boolean = buffer === original && buffer.position() in initialPosition..initialLimit &&
        buffer.limit() == initialLimit && isCurrent()
    fun isCurrent(): Boolean = runCatching(live).getOrDefault(false)

    /** Only a real immutable ledger copy may retain the session beyond this codec callback. */
    fun retainOwnedTail(buffer: java.nio.ByteBuffer, range: dev.usbdac.media3.PlayerPcmOwnedRange,
        predecessorCurrent: () -> Boolean, outputPolicyCurrent: () -> Boolean): PlatformDrmOwnedTailAuthority? {
        if (android.os.Looper.myLooper() !== handler.looper || !canCopy(buffer) || !range.isCurrent()) return null
        val end = runCatching { Math.addExact(range.originalPosition, range.byteLength) }.getOrNull() ?: return null
        if (range.originalPosition < initialPosition || end > initialLimit ||
            !range.matchesCopiedFrom(buffer, range.originalPosition, end)) return null
        val ticket = try { retirement.register("PROTECTED_PCM_SESSION_REF") } catch (_: IllegalStateException) { return null }
        try { session.acquire(null) } catch (failure: Throwable) { ticket.unknown("protected session acquire disposition unknown"); throw failure }
        return PlatformDrmOwnedTailAuthority(range, session, handler, ticket) {
            sourceCurrent() && sessionCurrent() && predecessorCurrent() && outputPolicyCurrent()
        }
    }
}

/** Retained session is released on its Media3 playback looper after owned data settles/cancels. */
internal class PlatformDrmOwnedTailAuthority internal constructor(private val range: dev.usbdac.media3.PlayerPcmOwnedRange,
    private val session: DrmSession, private val handler: android.os.Handler, private val ticket: PlaybackRetirementTicket,
    private val live: () -> Boolean) : AutoCloseable {
    private val closed = java.util.concurrent.atomic.AtomicBoolean(false)
    fun isCurrent(): Boolean = !closed.get() && range.isCurrent() && runCatching(live).getOrDefault(false)
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        ticket.releaseRequested()
        val release = Runnable {
            try { session.release(null); ticket.quiescent() }
            catch (failure: Throwable) { ticket.failed("protected session reference release failed") }
        }
        if (android.os.Looper.myLooper() === handler.looper) release.run()
        else if (!handler.post(release)) ticket.unknown("protected session release could not be posted")
    }
}

/** The stock renderer scopes this evidence to its synchronous PCM output call. */
@OptIn(UnstableApi::class)
internal interface PlatformDrmAudioSink {
    fun bindPlatformReadAuthority(authority: PlatformDrmReadAuthority?) {}
    fun armProtectedRollover(): Boolean
    fun beginPlatformCapability(protectedContent: Boolean)
    fun endPlatformCapability()
    fun stagePlatformOutput(protectedContent: Boolean, layout: PlatformProducerLayout?)
    fun beginPlatformBuffer(protectedContent: Boolean, permitsDirect: Boolean, report: PlatformDrmReportContext?)
    fun endPlatformBuffer()
    fun protectedAcceptance(): PlatformDrmPcmRoutingSink.Acceptance?
    fun confirmsNoProtectedDirectOutput(): Boolean
    fun requestPlatformRestartRetirement(marker: Any): Boolean
    fun cancelPlatformRestartRetirement(marker: Any): Boolean
    fun advancePlatformRestartRetirement(marker: Any, shouldPlay: Boolean): PlatformRestartRetirement
}

internal data class PlatformProducerLayout(val sampleRate: Int, val channelCount: Int, val pcmEncoding: Int,
    val positions: List<dev.usbdac.CaptureChannelPosition>)

internal sealed interface PlatformRestartRetirement {
    data object Waiting : PlatformRestartRetirement
    data object Retired : PlatformRestartRetirement
    data class Unavailable(val reason: String) : PlatformRestartRetirement
}

internal data class PlatformDrmReportContext(
    val selected: PlatformDrmSelectedVisitTracker.Selected?,
    val binding: PlatformDrmSelectedVisitTracker.StreamBinding,
    val mimeType: String?,
    val scheme: String,
    val decoderName: String?,
    val trust: PlatformDrmTrust,
)
