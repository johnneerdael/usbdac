package dev.usbdac.formats.archive

import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import dev.usbdac.formats.essential.NativeAudioBackendRegistration
import dev.usbdac.formats.essential.NativeBackendInspection
import dev.usbdac.formats.essential.NativeBackendDescriptor
import dev.usbdac.formats.essential.NativeBackendProbe
import dev.usbdac.formats.essential.NativeBackendRequest
import dev.usbdac.formats.essential.NativeNormalizedBlock
import dev.usbdac.formats.essential.PreparedNativeAudioInput
import dev.usbdac.formats.essential.NativeSeekResult
import dev.usbdac.media3.NativePcmNumericKind
import dev.usbdac.sourceio.StableLocalDataSource
import dev.usbdac.sourceio.OwnedLocalInputLease
import dev.usbdac.sourceio.SourceChangedException
import dev.usbdac.sourceio.LocalCandidateRefusedException
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** The first archive backend: known-total local PCM WV, with explicit hybrid policy. */
@OptIn(UnstableApi::class)
internal fun interface WavPackDebugFaultFactory {
    fun create(associationId: String, correctionSha256: ByteArray, owner: OwnedLocalInputLease): WavPackCorrectionProbe?
}
internal interface WavPackCorrectionProbe { val input: OwnedLocalInputLease; fun arm() }

internal class WavPackBackend(private val resolver: WavPackCompanionResolver?, private val gate: ResolverGate,
    private val debugFault: WavPackDebugFaultFactory? = null) : NativeAudioBackendRegistration {
    override val id: String = "libwavpack-5.9.0-pcm"
    override fun recognizes(prefix: ByteArray): Boolean = prefix.size >= 4 && prefix[0] == 'w'.code.toByte() &&
        prefix[1] == 'v'.code.toByte() && prefix[2] == 'p'.code.toByte() && prefix[3] == 'k'.code.toByte()

    override fun probe(prefix: ByteArray): NativeBackendProbe = when {
        !recognizes(prefix) -> NativeBackendProbe.NOT_CANDIDATE
        prefix.size < 32 -> NativeBackendProbe.NEED_UP_TO_1084
        prefix[27].toInt() and 0x80 != 0 -> NativeBackendProbe.NOT_CANDIDATE
        else -> NativeBackendProbe.CANDIDATE
    }

    override fun inspect(request: NativeBackendRequest): NativeBackendInspection {
        val main = WavPackNativeIo(request.input, request.attemptToken, request.cancelled, false)
        val native = WavPackNativeInput.prepare(main, request.retirementRegistry)
        return object : NativeBackendInspection {
            private var used = false
            @Synchronized override fun commit(): PreparedNativeAudioInput {
                check(!used); used = true
                return finishPreparation(request, main, native)
            }
            @Synchronized override fun close() { if (!used) { used = true; native.close() } }
        }
    }
    override fun prepare(request: NativeBackendRequest): PreparedNativeAudioInput = inspect(request).use { it.commit() }
    private fun finishPreparation(request: NativeBackendRequest, main: WavPackNativeIo, native: WavPackNativeInput): PreparedNativeAudioInput {
        var correction: StableLocalDataSource? = null
        var correctionIo: WavPackNativeIo? = null
        var mainHash: ByteArray? = null; var correctionHash: ByteArray? = null
        var associationId: String? = null
        try {
            var lossy = false
            if (!native.hybrid()) native.finish(null, null, null, false)
            else {
                val selected = if (resolver == null) WavPackCompanionResult.Absent else {
                    val now = SystemClock.elapsedRealtime()
                    val outcome = gate.await(resolver, WavPackCompanionRequest(request.associationKey, request.input.resourceReceipt(), request.attemptToken),
                        request.cancelled, SystemClock::elapsedRealtime, now + 2000)
                    when (outcome) {
                        is ResolverGate.Outcome.Resolved -> outcome.value
                        ResolverGate.Outcome.Busy -> throw WavPackException("resolver_busy")
                        ResolverGate.Outcome.Cancelled -> throw WavPackException("cancelled")
                        ResolverGate.Outcome.TimedOut -> throw WavPackException("resolver_timeout")
                        ResolverGate.Outcome.Failed -> throw WavPackException("resolver_failed")
                    }
                }
                if (request.cancelled()) throw WavPackException("cancelled")
                when (selected) {
                    WavPackCompanionResult.Absent -> throw WavPackException("missing_correction")
                    is WavPackCompanionResult.Refused -> throw WavPackException("association_refused")
                    is WavPackCompanionResult.MainOnlyLossy -> { lossy = true; associationId = selected.explicitPlanId; native.finish(null, null, null, true) }
                    is WavPackCompanionResult.Corrected -> {
                        val spec = selected.correction; val uri = spec.uri
                        associationId = selected.associationId
                        if (uri.scheme != "file" || !uri.authority.isNullOrEmpty() || uri.query != null || uri.fragment != null ||
                            uri.path?.startsWith("/") != true || uri.path?.startsWith("/android_asset/") != false ||
                            spec.httpMethod != androidx.media3.datasource.DataSpec.HTTP_METHOD_GET || spec.httpBody != null)
                            throw WavPackException("correction_source_unqualified")
                        val correctionOwner = StableLocalDataSource(); correction = correctionOwner; correctionOwner.open(spec)
                        val expectedMain = selected.expectedMainSha256(); val expectedCorrection = selected.expectedCorrectionSha256()
                        mainHash = expectedMain; correctionHash = expectedCorrection
                        val receipt = VerifiedWavPackPair.verify(request.input, correctionOwner, request.attemptToken, expectedMain, expectedCorrection,
                            request.cancelled, SystemClock::elapsedRealtime, SystemClock.elapsedRealtime() + 60000)
                        val probe = debugFault?.create(selected.associationId, expectedCorrection, correctionOwner)
                        val secondary = WavPackNativeIo(probe?.input ?: correctionOwner, request.attemptToken, request.cancelled, true); correctionIo = secondary
                        main.authorize(receipt); secondary.authorize(receipt)
                        native.finish(secondary, expectedMain, expectedCorrection, false)
                        probe?.arm()
                    }
                }
            }
            if (request.cancelled()) throw WavPackException("cancelled")
            val descriptor = native.descriptor()
            if (descriptor.sampleRate != 48000 || descriptor.channels != 2 || descriptor.bits !in setOf(16, 24, 32) ||
                (descriptor.numericKind == NativePcmNumericKind.IEEE_FLOAT32 && descriptor.bits != 32))
                throw WavPackException("profile_unqualified")
            return Prepared(native, correction, request, descriptor, lossy, main, correctionIo, mainHash, correctionHash, associationId).also { correction = null }
        } catch (failure: Throwable) {
            try { native.close() } catch (close: Throwable) { failure.addSuppressed(close) }
            try { correction?.close() } catch (close: Throwable) { failure.addSuppressed(close) }
            when (failure) {
                is SourceChangedException -> throw WavPackException("source_changed").also { it.initCause(failure) }
                is LocalCandidateRefusedException -> throw WavPackException("source_io").also { it.initCause(failure) }
                else -> throw failure
            }
        }
    }

    private class Prepared(initialNative: WavPackNativeInput, private val correction: StableLocalDataSource?,
        private val request: NativeBackendRequest, private val info: WavPackDescriptor, private val lossy: Boolean,
        private val mainIo: WavPackNativeIo, private val correctionIo: WavPackNativeIo?,
        private val mainHash: ByteArray?, private val correctionHash: ByteArray?, private val associationId: String?) : PreparedNativeAudioInput {
        @Volatile private var native: WavPackNativeInput? = initialNative
        private val nativeFidelity = when {
            info.nativeMode and 4 == 0 && info.nativeMode and 2 != 0 -> "pure_lossless"
            info.nativeMode and 4 != 0 && info.nativeMode and 1 != 0 && info.nativeMode and 2 != 0 -> "hybrid_corrected"
            info.nativeMode and 4 != 0 && info.nativeMode and 1 == 0 && lossy -> "hybrid_without_correction"
            else -> throw WavPackException("native_mode_mismatch")
        }
        override val descriptor = NativeBackendDescriptor("libwavpack-5.9.0-pcm", "WavPack", "audio/wavpack", info.sampleRate,
            info.channels, info.bits, info.totalFrames, info.numericKind, info.floatNormExp, false,
            nativeFidelity, "wavpack_channel_identities", info.nativeMode, info.channelIdentities, associationId,
            drainRole = if (info.numericKind == NativePcmNumericKind.SIGNED_MSB_INT32) dev.usbdac.media3.NativeDrainRole.VERIFIED_INTEGER_PREDECESSOR else dev.usbdac.media3.NativeDrainRole.NONE)
        private var epoch = 0L; private var nextFrame = 0L; private var atEnd = false
        override fun next(): NativeNormalizedBlock? {
            if (atEnd) return null
            val wire = checkNotNull(native).next() ?: run { if (nextFrame != info.totalFrames) throw WavPackException("short_output"); atEnd = true; return null }
            if (wire.size < 40) throw WavPackException("invalid_block")
            val b = ByteBuffer.wrap(wire).order(ByteOrder.LITTLE_ENDIAN)
            if (b.int != 0x32425657) throw WavPackException("invalid_block")
            val start = b.long; val frames = b.int; val numeric = b.int; val bytes = b.int
            val groupStart = b.long; val groupFrames = b.int; val verified = b.int
            if (start != nextFrame || frames <= 0 || numeric != (if (info.numericKind == NativePcmNumericKind.IEEE_FLOAT32) 1 else 0) ||
                verified != 1 || groupStart < 0 || groupFrames <= 0 || start < groupStart || start - groupStart > groupFrames.toLong() - frames ||
                bytes != b.remaining() || bytes.toLong() != frames.toLong() * info.channels * 4 || bytes > 65536 || frames.toLong() > info.totalFrames - start)
                throw WavPackException("invalid_block")
            val payload = ByteArray(bytes); b.get(payload); nextFrame += frames
            return NativeNormalizedBlock(epoch, start, frames, info.numericKind, payload, info.channels, groupStart, groupFrames)
        }
        override fun seek(targetFrame: Long, nextEpoch: Long): NativeSeekResult {
            if (targetFrame !in 0..info.totalFrames || nextEpoch <= epoch || nextEpoch == Long.MAX_VALUE) throw WavPackException("invalid_seek")
            if (targetFrame < info.totalFrames) checkNotNull(native).seek(targetFrame, nextEpoch + 1)
            epoch = nextEpoch; nextFrame = targetFrame; atEnd = targetFrame == info.totalFrames
            return NativeSeekResult(nextEpoch, targetFrame, atEnd, "NATIVE_GROUP")
        }
        override fun retireDecoder() { val previous = native; native = null; previous?.close() }
        override fun reprepare() {
            check(native == null)
            request.input.validateIdentity(); correction?.validateIdentity()
            val replacement = WavPackNativeInput.prepare(mainIo, request.retirementRegistry)
            try {
                val hybrid = replacement.hybrid()
                if (hybrid != (info.nativeMode and 4 != 0)) throw WavPackException("source_changed")
                replacement.finish(correctionIo, mainHash, correctionHash, lossy)
                if (replacement.descriptor() != info) throw WavPackException("source_changed")
                native = replacement
            } catch (failure: Throwable) {
                try { replacement.close() } catch (close: Throwable) { failure.addSuppressed(close) }
                throw failure
            }
        }
        override fun cancel() { native?.cancel(); correction?.cancel(); request.input.cancel() }
        override fun close() {
            var failure: Throwable? = null
            try { retireDecoder() } catch (e: Throwable) { failure = e }
            try { correction?.close() } catch (e: Throwable) { if (failure == null) failure = e else failure.addSuppressed(e) }
            if (failure != null) throw IOException("WavPack retirement failed", failure)
        }
    }
}
