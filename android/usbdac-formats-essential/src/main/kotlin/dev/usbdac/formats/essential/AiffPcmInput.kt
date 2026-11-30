package dev.usbdac.formats.essential

import dev.usbdac.media3.NativePcmNumericKind
import dev.usbdac.sourceio.OwnedLocalInputLease
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Direct integer/float AIFF sample lane over the admitted stable owner; no native URL. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class AiffPcmInput(private val owner: OwnedLocalInputLease, private val evidence: AiffHeaderScan.Evidence,
    private val cancelledByHost: () -> Boolean, private val verifyHeaders: () -> Unit,
    private val sourceId: String = "aiff-pcm", private val sourceMime: String = "audio/aiff", private val sourceOrigin: String = "AIFF") : PreparedNativeAudioInput {
    private val receipt = owner.resourceReceipt()
    private val float = evidence.compression in setOf("fl32", "FL32")
    private val width = evidence.bits / 8
    private val frameBytes = width * evidence.channels
    override val descriptor = NativeBackendDescriptor(sourceId, evidence.compression, sourceMime, evidence.sampleRate,
        evidence.channels, evidence.bits, evidence.frames, if (float) NativePcmNumericKind.IEEE_FLOAT32 else NativePcmNumericKind.SIGNED_MSB_INT32,
        null, false, "source_pcm_exact", "source_channel_order", 0, (1..evidence.channels).toList(), origin = sourceOrigin,
        sourcePrecisionBits = evidence.bits, seekMethod = "POSITIONAL_PCM", requiresActivation = true)
        .also { if (!float) it.markOriginalIntegerPrecision() }
    @Volatile private var cancelled = false
    private var active = false; private var frame = 0L; private var epoch = 0L
    private fun checkOwner() {
        if (cancelled || cancelledByHost() || owner.isCancelled()) throw IOException("AIFF input cancelled")
        owner.validateIdentity(); if (owner.resourceReceipt() != receipt) throw SourceChangedException("AIFF owner changed")
    }
    override fun activate() { checkOwner(); check(!active); active = true }
    override fun retireDecoder() { active = false }
    override fun reprepare() { activate() }
    override fun cancel() { cancelled = true }
    override fun close() { active = false }
    override fun seek(targetFrame: Long, nextEpoch: Long): NativeSeekResult {
        if (!active || targetFrame !in 0..evidence.frames || nextEpoch < 0) throw IOException("AIFF seek unavailable")
        checkOwner(); verifyHeaders(); checkOwner(); frame = targetFrame; epoch = nextEpoch
        return NativeSeekResult(epoch, frame, frame == evidence.frames, "POSITIONAL_PCM")
    }
    override fun next(): NativeNormalizedBlock? {
        checkOwner(); if (!active) throw IOException("AIFF input inactive")
        if (frame == evidence.frames) return null
        val count = minOf(2048L, evidence.frames - frame).toInt()
        val source = ByteArray(Math.multiplyExact(count, frameBytes))
        val position = Math.addExact(evidence.dataOffset, Math.multiplyExact(frame, frameBytes.toLong()))
        var at = 0
        while (at < source.size) {
            val n = owner.readAt(Math.addExact(position, at.toLong()), source, at, source.size - at)
            checkOwner(); if (n <= 0 || n > source.size - at) throw IOException("AIFF sample truncated"); at += n
        }
        val start = frame; frame += count
        return NativeNormalizedBlock(epoch, start, count, descriptor.numericKind, normalizeAiffPcm(source, evidence.compression, evidence.bits), evidence.channels,
            NativeSpanProof.RenderedEngineSpan(start, count))
    }
}

internal fun normalizeAiffPcm(source: ByteArray, compression: String, bits: Int): ByteArray {
    val width = bits / 8
    require(source.size % width == 0)
    val output = ByteBuffer.allocate(Math.multiplyExact(source.size / width, 4)).order(ByteOrder.LITTLE_ENDIAN)
    val little = compression == "sowt"
    val floating = compression in setOf("fl32", "FL32")
    repeat(source.size / width) { sample ->
        val offset = sample * width
        var word = 0
        repeat(width) { lane ->
            val index = if (little) offset + width - 1 - lane else offset + lane
            word = (word shl 8) or (source[index].toInt() and 255)
        }
        if (!floating && bits < 32) word = word shl (32 - bits)
        if (floating && word and 0x7f800000 == 0x7f800000) throw IOException("Nonfinite AIFF float")
        output.putInt(word)
    }
    return output.array()
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class AiffPcmRegistration : NativeAudioBackendRegistration, NativeHostBackendRegistration {
    override val id = "aiff-pcm"
    override fun recognizes(prefix: ByteArray): Boolean = prefix.size >= 12 &&
        String(prefix, 0, 4, Charsets.US_ASCII) == "FORM" && String(prefix, 8, 4, Charsets.US_ASCII) in setOf("AIFF", "AIFC")
    override fun requiredPrefixBytes(prefix: ByteArray): Int = if (recognizes(prefix)) AiffAuStreamProbe.requiredAiff(prefix) else prefix.size
    override fun prepareHost(request: NativeHostBackendRequest): PreparedNativeAudioInput {
        val prefix = request.prefix(); val formLength = Math.addExact(8L, AiffAuStreamProbe.u32(prefix, 4))
        val sourceLength = request.input.size()
        if (sourceLength >= 0 && sourceLength != formLength) throw NativeFormatException("AIFF FORM extent")
        val cursor = ContainerHeaderCursor(formLength, { position, destination, offset, count ->
            if (position < 0 || position > prefix.size || count.toLong() > prefix.size - position) -1
            else { prefix.copyInto(destination, offset, position.toInt(), position.toInt() + count); count }
        }, { if (request.input.isCancelled()) throw IOException("AIFF source cancelled") },
            { android.os.SystemClock.elapsedRealtime() }, android.os.SystemClock.elapsedRealtime() + 2000)
        val evidence = when (val result = AiffHeaderScan.inspect(cursor, stopAtSound = true)) {
            is AiffHeaderScan.Result.Qualified -> result.evidence
            is AiffHeaderScan.Result.Unqualified -> throw NativeBackendFailure("profile_unqualified", false)
            is AiffHeaderScan.Result.Corrupt -> throw NativeFormatException(result.reason)
        }
        validateAiffProfile(evidence)
        return AiffAuStreamInput(request.input, prefix, evidence.compression, evidence.channels, evidence.bits,
            evidence.sampleRate, evidence.frames, evidence.dataOffset, evidence.dataBytes, formLength,
            "aiff-pcm", "audio/aiff", "AIFF")
    }
    override fun inspect(request: NativeBackendRequest): NativeBackendInspection {
        val prepared = prepare(request)
        return object : NativeBackendInspection {
            private var value: PreparedNativeAudioInput? = prepared
            override fun commit(): PreparedNativeAudioInput = checkNotNull(value).also { value = null }
            override fun close() { value?.close(); value = null }
        }
    }
    override fun prepare(request: NativeBackendRequest): PreparedNativeAudioInput {
        val owner = request.input; val receipt = owner.resourceReceipt()
        val now = { android.os.SystemClock.elapsedRealtime() }; val deadline = now() + 2000
        fun active() {
            if (request.cancelled() || owner.isCancelled()) throw IOException("AIFF preflight cancelled")
            owner.validateIdentity(); if (owner.resourceReceipt() != receipt) throw SourceChangedException("AIFF owner changed")
        }
        val cursor = ContainerHeaderCursor(owner.grantedLength(), owner::readAt, ::active, now, deadline)
        active()
        val result = AiffHeaderScan.inspect(cursor)
        val evidence = when (result) {
            is AiffHeaderScan.Result.Qualified -> result.evidence
            is AiffHeaderScan.Result.Unqualified -> throw NativeBackendFailure("profile_unqualified", false)
            is AiffHeaderScan.Result.Corrupt -> throw NativeFormatException(result.reason)
        }
        validateAiffProfile(evidence)
        cursor.verifyRawEvidence(deadline, admission = true); active()
        val verify = { active(); cursor.verifyRawEvidence(); active() }
        return if (evidence.compression in setOf("ima4", "alaw", "ulaw")) AiffImaInput(owner, evidence, request.cancelled, verify)
        else AiffPcmInput(owner, evidence, request.cancelled, verify)
    }
}

private fun validateAiffProfile(evidence: AiffHeaderScan.Evidence) {
        if (evidence.blockSize != 0L || when (evidence.compression) {
                "NONE" -> evidence.bits !in setOf(8, 16, 24, 32)
                "sowt" -> evidence.bits != 16
                "fl32", "FL32" -> evidence.bits != 32
                "ima4" -> evidence.bits != 16 || (evidence.sampleRate.toLong() * evidence.channels * 34) % 64 != 0L
                "alaw", "ulaw" -> evidence.bits != 16
                else -> true
            }) throw NativeBackendFailure("profile_unqualified", false)
}
