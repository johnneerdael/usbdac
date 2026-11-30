package dev.usbdac.formats.vgmstream

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import dev.usbdac.formats.essential.NativeAudioBackendRegistration
import dev.usbdac.formats.essential.NativeBackendDescriptor
import dev.usbdac.formats.essential.NativeBackendFailure
import dev.usbdac.formats.essential.NativeBackendInspection
import dev.usbdac.formats.essential.NativeBackendLength
import dev.usbdac.formats.essential.NativeBackendProbe
import dev.usbdac.formats.essential.NativeBackendRequest
import dev.usbdac.formats.essential.NativeNormalizedBlock
import dev.usbdac.formats.essential.NativeSeekResult
import dev.usbdac.formats.essential.NativeSpanProof
import dev.usbdac.formats.essential.PreparedNativeAudioInput
import dev.usbdac.media3.NativePcmNumericKind
import java.security.MessageDigest
import java.io.IOException

/** Explicit association-scoped program choice and trusted ordered stereo map. */
public data class VgmstreamSelection(val program: Int = 0, val trustedStereoFlFr: Boolean = false) {
    init { require(program in 0..3) }
}

@OptIn(UnstableApi::class)
internal class VgmstreamBackend(selections: Map<String, VgmstreamSelection>) : NativeAudioBackendRegistration {
    private val choices = selections.toMap().also { map ->
        require(map.size <= 256 && map.keys.all { it.isNotBlank() && it.length <= 256 })
    }
    override val id = "vgmstream-5bc6ae5-clear-s16-v1"
    override val requiresOrderedPreparation = true
    override fun recognizes(prefix: ByteArray): Boolean = probe(prefix) == NativeBackendProbe.CANDIDATE
    override fun probe(prefix: ByteArray): NativeBackendProbe {
        if (prefix.size < 4) return NativeBackendProbe.NOT_CANDIDATE
        val magic = String(prefix, 0, 4, Charsets.US_ASCII)
        if (magic in setOf("RSTM", "CSTM", "FSTM", "FSB1", "FSB2")) return NativeBackendProbe.CANDIDATE
        if (prefix.indices.take(4).all { (prefix[it].toInt() and 0x7f) == intArrayOf(0x48,0x43,0x41,0)[it] }) return NativeBackendProbe.CANDIDATE
        if (prefix[0] == 0x80.toByte() && prefix[1] == 0.toByte()) {
            if (prefix.size < 20) return NativeBackendProbe.NEED_UP_TO_1084
            if ((prefix[4].toInt() and 255) in 2..4 && prefix[5] == 0x12.toByte() && prefix[6] == 4.toByte())
                return NativeBackendProbe.CANDIDATE
        }
        return NativeBackendProbe.NOT_CANDIDATE
    }
    override fun inspect(request: NativeBackendRequest): NativeBackendInspection {
        val selection = request.associationKey?.let { choices[it] } ?: VgmstreamSelection()
        val header = VgmstreamHeaders.inspect(request, selection.program)
        if (header.channels == 2 && !selection.trustedStereoFlFr) throw NativeBackendFailure("stereo_layout_unqualified", false)
        return object : NativeBackendInspection {
            private var used = false
            @Synchronized override fun commit(): PreparedNativeAudioInput {
                check(!used); used = true
                if (request.cancelled()) throw NativeBackendFailure("cancelled", false)
                return Prepared(request, header, selection, id)
            }
            @Synchronized override fun close() { used = true }
        }
    }
    override fun prepare(request: NativeBackendRequest): PreparedNativeAudioInput = inspect(request).use { it.commit() }

    private class Prepared(private val request: NativeBackendRequest, private val source: VgmstreamHeader,
                           selection: VgmstreamSelection, id: String) : PreparedNativeAudioInput {
        private val settings = "v1:${source.profile}:${source.selectedProgram}:stereo=${selection.trustedStereoFlFr}:one-pass"
        private val settingsHash = MessageDigest.getInstance("SHA-256").digest(settings.toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        override val descriptor = NativeBackendDescriptor(id, source.codec, "audio/x-vgmstream", source.rate,
            source.channels, 16, source.frames, NativePcmNumericKind.SIGNED_MSB_INT32, null, false,
            "rendered", if (source.channels == 1) "source_mono_unmapped" else "trusted_caller_stereo_fl_fr",
            0, if (source.channels == 1) listOf(0) else listOf(1,2), null,
            NativeBackendLength.ExactKnown(source.frames), "VGMSTREAM", 16,
            "5bc6ae578876b1e75bec581c8eb264b2cc8a9c66", settingsHash,
            "VGMSTREAM_NATIVE_SAMPLE", true)
        @Volatile private var session: VgmstreamSession? = null
        @Volatile private var cancelled = false
        private var closed = false
        private var epoch = 0L
        private var nativeEpoch = 0L
        private var nextFrame = 0L
        private var terminal = false
        private var evidence: String? = null
        private var retirementFailure: Throwable? = null
        private inline fun <T> nativeCall(block: () -> T): T = try { block() }
        catch (failure: VgmstreamException) {
            throw NativeBackendFailure(failure.code, false).also { it.initCause(failure) }
        }

        private fun validateRoot() {
            if (cancelled || request.cancelled()) throw NativeBackendFailure("cancelled", false)
            request.input.validateIdentity()
            if (request.input.resourceReceipt() != source.receipt || request.input.grantedLength() != source.receipt.grantLength)
                throw NativeBackendFailure("source_changed", false)
        }
        override fun activate() {
            check(!closed && session == null)
            validateRoot()
            val borrow = VgmstreamBorrowedInput(request.input, source.receipt) { cancelled || request.cancelled() }
            val created = try {
                nativeCall { VgmstreamSession.prepareBorrowed(listOf(VgmstreamMember(source.name, borrow, 0, source.receipt.grantLength)),
                    source.name, source.program, VgmstreamPlan()) }
            } catch (failure: Throwable) {
                borrow.close()
                if (failure is NativeBackendFailure && failure.reason == "retirement_failed") retirementFailure = failure
                throw failure
            }
            session = created
            try {
                validateRoot()
                val actual = nativeCall { created.info() }
                if (actual.admissionVersion != 1 || actual.profile != source.profile || actual.channels != source.channels ||
                    actual.inputChannels != source.channels || actual.sampleRate != source.rate || actual.sampleFormat != 1 ||
                    actual.sampleSize != 2 || actual.streamFrames != source.frames || actual.playFrames != source.frames ||
                    actual.forever || actual.programCount != source.programCount || actual.program != source.program)
                    throw NativeBackendFailure("descriptor_mismatch", false)
                nativeEpoch = actual.epoch
                nextFrame = 0; terminal = false
                evidence = "profile=${source.profile} program=${source.selectedProgram} settings=$settingsHash"
            } catch (failure: Throwable) {
                try { created.closeBorrowed(); session = null }
                catch (close: Throwable) { retirementFailure = close; failure.addSuppressed(close) }
                throw failure
            }
        }
        override fun activationEvidence(): String? = evidence
        override fun next(): NativeNormalizedBlock? {
            if (closed || cancelled || request.cancelled()) throw NativeBackendFailure("cancelled", false)
            if (terminal) return null
            val current = session ?: throw NativeBackendFailure("engine_not_activated", false)
            val block = nativeCall { current.render(1024) }
            var owned: VgmstreamBlock? = null
            nativeCall { current.commit(block) { owned = it.copy(bytes = it.bytes.copyOf()) } }
            val captured = checkNotNull(owned)
            if (captured.epoch != nativeEpoch || captured.frames !in 0..1024 ||
                captured.bytes.size != captured.frames * source.channels * 2 || captured.frames.toLong() > source.frames-nextFrame)
                throw NativeBackendFailure("invalid_render_block", false)
            if (captured.frames == 0) {
                if (!captured.done || nextFrame != source.frames) throw NativeBackendFailure("short_output", false)
                terminal = true; return null
            }
            val start = nextFrame
            nextFrame += captured.frames
            if (captured.done) {
                if (nextFrame != source.frames) throw NativeBackendFailure("short_output", false)
                terminal = true
            }
            val bytes = VgmstreamNormalizedPcm.widen(captured.bytes, captured.frames, source.channels)
            return NativeNormalizedBlock(epoch, start, captured.frames, NativePcmNumericKind.SIGNED_MSB_INT32,
                bytes, source.channels, NativeSpanProof.RenderedEngineSpan(start, captured.frames))
        }
        override fun seek(targetFrame: Long, nextEpoch: Long): NativeSeekResult {
            if (targetFrame < 0 || nextEpoch <= epoch || nextEpoch == Long.MAX_VALUE) throw NativeBackendFailure("invalid_seek", false)
            val current = session ?: throw NativeBackendFailure("engine_not_activated", false)
            val bounded = targetFrame.coerceAtMost(source.frames)
            val actual = if (bounded == source.frames) source.frames else nativeCall { current.seek(bounded) }
            if (actual !in 0..source.frames || (bounded < source.frames && actual == source.frames))
                throw NativeBackendFailure("invalid_seek_landing", false)
            epoch = nextEpoch; nextFrame = actual; terminal = actual == source.frames
            nativeEpoch = nativeCall { current.info() }.epoch
            return NativeSeekResult(epoch, actual, terminal, "VGMSTREAM_NATIVE_SAMPLE")
        }
        override fun retireDecoder() {
            val previous = session ?: run {
                retirementFailure?.let { throw IOException("vgmstream decoder retirement failed", it) }
                return
            }
            try { previous.closeBorrowed() } catch (failure: VgmstreamException) {
                retirementFailure = failure
                throw IOException("vgmstream decoder retirement ${failure.code}", failure)
            } // retain the reference if retirement is unresolved
            session = null; evidence = null
        }
        override fun reprepare() { check(session == null && !closed); validateRoot(); activate() }
        override fun cancel() {
            cancelled = true
            try { session?.cancel() } finally { request.input.cancel() }
        }
        override fun close() { if (!closed) { retireDecoder(); closed = true } }
    }
}
