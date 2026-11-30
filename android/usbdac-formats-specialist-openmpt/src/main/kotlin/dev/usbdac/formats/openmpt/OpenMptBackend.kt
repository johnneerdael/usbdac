package dev.usbdac.formats.openmpt

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import dev.usbdac.formats.essential.NativeAudioBackendRegistration
import dev.usbdac.formats.essential.NativeBackendDescriptor
import dev.usbdac.formats.essential.NativeBackendLength
import dev.usbdac.formats.essential.NativeBackendProbe
import dev.usbdac.formats.essential.NativeBackendRequest
import dev.usbdac.formats.essential.NativeNormalizedBlock
import dev.usbdac.formats.essential.NativeSeekResult
import dev.usbdac.formats.essential.NativeSpanProof
import dev.usbdac.formats.essential.PreparedNativeAudioInput
import dev.usbdac.media3.NativePcmNumericKind
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/** Bounded plain MOD/XM/IT; recognition is content-based and creates no engine. */
@OptIn(UnstableApi::class)
internal class OpenMptBackend(private val repeatCount: Int = 0) : NativeAudioBackendRegistration {
    init { require(repeatCount in 0..1) }
    override val id = "openmpt-0.8.10-plain"
    override val requiresOrderedPreparation = true
    override fun recognizes(prefix: ByteArray): Boolean = probe(prefix) == NativeBackendProbe.CANDIDATE
    override fun probe(prefix: ByteArray): NativeBackendProbe {
        fun starts(text: String) = prefix.size >= text.length && prefix.copyOfRange(0, text.length).contentEquals(text.toByteArray(Charsets.US_ASCII))
        if (starts("IMPM") || starts("Extended Module: ")) return NativeBackendProbe.CANDIDATE
        if (prefix.size >= 1084) return if (String(prefix, 1080, 4, Charsets.US_ASCII) == "M.K.") NativeBackendProbe.CANDIDATE else NativeBackendProbe.NOT_CANDIDATE
        return NativeBackendProbe.NEED_UP_TO_1084
    }
    override fun prepare(request: NativeBackendRequest): PreparedNativeAudioInput {
        val native = OpenMptNativeInput.prepare(OpenMptNativeIo(request.input, request.cancelled))
        try {
            val info = native.info()
            val codec = when (info.kind) { 1 -> "MOD"; 2 -> "XM"; 3 -> "IT"; else -> throw OpenMptException("profile_unqualified") }
            return Prepared(native, request, info, codec, repeatCount)
        } catch (failure: Throwable) { try { native.close() } catch (close: Throwable) { failure.addSuppressed(close) }; throw failure }
    }

    private class Prepared(private val native: OpenMptNativeInput, private val request: NativeBackendRequest,
        info: OpenMptInfo, codec: String, private val repeatCount: Int) : PreparedNativeAudioInput {
        private val settings = "subsong=0;repeat=$repeatCount;rate=48000;stereo=100;gain=0;interp=1;ramping=0;amiga=0;end=stop"
        private val settingsHash = MessageDigest.getInstance("SHA-256").digest(settings.toByteArray()).joinToString("") { "%02x".format(it.toInt() and 255) }
        override val descriptor = NativeBackendDescriptor("openmpt-0.8.10-plain", codec, "audio/x-${codec.lowercase()}", 48000, 2, 32, C.TIME_UNSET,
            NativePcmNumericKind.IEEE_FLOAT32, null, false, "rendered", "engine_stereo_fl_fr", 0, listOf(1, 2), null,
            NativeBackendLength.RenderBounded(1_440_000), "OPENMPT", null, "0.8.10", settingsHash, "RECREATE_REPLAY", true,
            info.tracks, info.samples, info.title, dev.usbdac.media3.NativeDrainRole.DEFERRED_PLAIN_TRACKER)
        private var active = false; private var version: String? = null; private var epoch = 0L; private var nextFrame = 0L
        private var observedEnd: Long? = null; private var atEnd = false
        override fun activate() { if (!active) { version = native.activate(); native.setRepeat(repeatCount); active = true } }
        override fun activationEvidence(): String? = version?.let { "version=$it settings=$settingsHash" }
        override fun next(): NativeNormalizedBlock? {
            if (!active) throw OpenMptException("engine_not_activated")
            if (atEnd) return null
            val wire = native.render() ?: run { observedEnd = nextFrame; atEnd = true; return null }
            if (wire.size < 16) throw OpenMptException("invalid_render_block")
            val b = ByteBuffer.wrap(wire).order(ByteOrder.LITTLE_ENDIAN)
            if (b.int != 0x31524d4f) throw OpenMptException("invalid_render_block")
            val start = b.long; val frames = b.int
            if (start != nextFrame || frames !in 1..1024 || b.remaining() != frames * 8 || start > 1_440_000L - frames)
                throw OpenMptException("invalid_render_block")
            val payload = ByteArray(b.remaining()); b.get(payload); nextFrame += frames
            return NativeNormalizedBlock(epoch, start, frames, NativePcmNumericKind.IEEE_FLOAT32, payload, 2,
                NativeSpanProof.RenderedEngineSpan(start, frames))
        }
        override fun seek(targetFrame: Long, nextEpoch: Long): NativeSeekResult {
            if (!active || targetFrame < 0 || nextEpoch <= epoch || nextEpoch == Long.MAX_VALUE) throw OpenMptException("seek_unavailable")
            val end = observedEnd
            if (end != null && targetFrame >= end) { epoch = nextEpoch; nextFrame = end; atEnd = true; return NativeSeekResult(epoch, end, true, "RECREATE_REPLAY") }
            if (targetFrame > 1_440_000) throw OpenMptException("seek_unavailable")
            val replay = native.replay(targetFrame, nextEpoch)
            epoch = nextEpoch; nextFrame = replay.actualFrame; atEnd = replay.atEnd
            if (replay.atEnd) observedEnd = replay.actualFrame
            return NativeSeekResult(epoch, replay.actualFrame, replay.atEnd, "RECREATE_REPLAY")
        }
        override fun retireDecoder() { if (active) { native.retireModule(); active = false } }
        override fun reprepare() { check(!active); activate() }
        override fun cancel() { native.cancel(); request.input.cancel() }
        override fun close() { native.close(); active = false }
    }
}
