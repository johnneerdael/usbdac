package dev.usbdac.formats.essential

import dev.usbdac.media3.NativePcmNumericKind
import dev.usbdac.media3.PcmLayoutEvidence
import dev.usbdac.media3.PcmLayouts
import dev.usbdac.sourceio.OwnedLocalInputLease
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class Riff64Registration : NativeAudioBackendRegistration {
    override val id = "riff64-pcm"
    override fun recognizes(prefix: ByteArray): Boolean {
        // RF64 selection is performed separately after positional inspection, so
        // ordinary RF64 continues through the stock source.
        if (prefix.size < 12) return false
        if (String(prefix, 0, 4, Charsets.US_ASCII) == "BW64")
            return String(prefix, 8, 4, Charsets.US_ASCII) == "WAVE"
        val wave64Prefix = byteArrayOf(0x72, 0x69, 0x66, 0x66, 0x2e, 0x91.toByte(), 0xcf.toByte(), 0x11, 0xa5.toByte(), 0xd6.toByte(), 0x28, 0xdb.toByte())
        return prefix.copyOfRange(0, 12).contentEquals(wave64Prefix)
    }
    override fun inspect(request: NativeBackendRequest): NativeBackendInspection {
        val source = prepare(request)
        return object : NativeBackendInspection {
            private var value: PreparedNativeAudioInput? = source
            override fun commit() = checkNotNull(value).also { value = null }
            override fun close() { value?.close(); value = null }
        }
    }
    override fun prepare(request: NativeBackendRequest): PreparedNativeAudioInput =
        checkNotNull(prepare(request, retainStockRf64 = false))

    /** Return null when an RF64 source should retain its existing stock route. */
    fun prepareRf64IfRequired(request: NativeBackendRequest): PreparedNativeAudioInput? =
        prepare(request, retainStockRf64 = true)

    private fun inspectStream(request: NativeHostBackendRequest, retainStockRf64: Boolean): Riff64HeaderScan.Evidence? {
        val prefix = request.prefix()
        val length = Riff64StreamProbe.declaredLength(prefix)
        if (request.input.size() >= 0 && request.input.size() != length) throw NativeFormatException("WAVE container extent")
        val cursor = ContainerHeaderCursor(length, { position, destination, offset, count ->
            if (position < 0 || position > prefix.size || count.toLong() > prefix.size - position) -1
            else { prefix.copyInto(destination, offset, position.toInt(), position.toInt() + count); count }
        }, { if (request.input.isCancelled()) throw IOException("WAVE stream cancelled") },
            { android.os.SystemClock.elapsedRealtime() }, android.os.SystemClock.elapsedRealtime() + 2000)
        val evidence = when (val result = Riff64HeaderScan.inspect(cursor, stopAtData = true)) {
            is Riff64HeaderScan.Result.Qualified -> result.value
            is Riff64HeaderScan.Result.Unqualified -> {
                if (retainStockRf64) return null
                throw NativeBackendFailure("profile_unqualified", false)
            }
            is Riff64HeaderScan.Result.Corrupt -> throw NativeFormatException(result.reason)
        }
        return evidence
    }

    fun streamRf64UsesStock(request: NativeHostBackendRequest): Boolean {
        val evidence = inspectStream(request, retainStockRf64 = true) ?: return true
        return isStockRf64(evidence) && !canCarryDts(evidence)
    }

    private fun isStockRf64(evidence: Riff64HeaderScan.Evidence): Boolean =
        evidence.container == "RF64" && evidence.channels <= 2 && evidence.dataOffset <= Int.MAX_VALUE

    private fun canCarryDts(evidence: Riff64HeaderScan.Evidence): Boolean =
        !evidence.floating && evidence.channels == 2 && evidence.bits == 16 &&
            (evidence.waveMask == null || evidence.waveMask == 3)

    fun prepareStream(request: NativeHostBackendRequest, retainStockRf64: Boolean): PreparedNativeAudioInput? {
        val prefix = request.prefix()
        val evidence = inspectStream(request, retainStockRf64) ?: return null
        val stock = retainStockRf64 && isStockRf64(evidence)
        if (stock && !canCarryDts(evidence)) return null
        val start = Math.toIntExact(evidence.dataOffset)
        val bytes = minOf(evidence.dataBytes, DtsWaveCarrier.WINDOW_BYTES.toLong()).toInt()
        if (start > prefix.size || bytes > prefix.size - start) throw NativeFormatException("WAVE carrier prefix truncated")
        when (val verdict = DtsWaveCarrier.classify(prefix.copyOfRange(start, start + bytes), evidence.dataBytes) { request.input.isCancelled() }) {
            is DtsWaveCarrier.DtsCoreCarrier -> throw NativeFormatException("DTS carrier requires compressed decoder")
            is DtsWaveCarrier.Indeterminate -> throw NativeFormatException("DTS carrier indeterminate: ${verdict.reason}")
            is DtsWaveCarrier.Corrupt -> throw NativeFormatException("Invalid DTS carrier window")
            is DtsWaveCarrier.NoCarrierFoundInWindow -> Unit
        }
        if (stock) return null
        return Riff64StreamInput(request.input, evidence, prefix, Riff64StreamProbe.declaredLength(prefix))
    }

    private fun prepare(request: NativeBackendRequest, retainStockRf64: Boolean): PreparedNativeAudioInput? {
        val owner = request.input; val receipt = owner.resourceReceipt(); val now = { android.os.SystemClock.elapsedRealtime() }; val deadline = now() + 2000
        fun active() { if (request.cancelled() || owner.isCancelled()) throw IOException("WAVE64 preflight cancelled"); owner.validateIdentity(); if (owner.resourceReceipt() != receipt) throw SourceChangedException("WAVE64 owner changed") }
        val cursor = ContainerHeaderCursor(owner.grantedLength(), owner::readAt, ::active, now, deadline)
        val evidence = when (val result = Riff64HeaderScan.inspect(cursor)) {
            is Riff64HeaderScan.Result.Qualified -> result.value
            is Riff64HeaderScan.Result.Unqualified -> {
                if (retainStockRf64) return null
                throw NativeBackendFailure("profile_unqualified", false)
            }
            is Riff64HeaderScan.Result.Corrupt -> throw NativeFormatException(result.reason)
        }
        // Preserve the existing stock RF64 progressive path where its 32-bit data start is representable.
        val stock = retainStockRf64 && isStockRf64(evidence)
        if (stock && !canCarryDts(evidence)) return null
        val window = cursor.read(evidence.dataOffset, minOf(evidence.dataBytes, DtsWaveCarrier.WINDOW_BYTES.toLong()).toInt())
        when (val verdict = DtsWaveCarrier.classify(window, evidence.dataBytes) { request.cancelled() || owner.isCancelled() || now() > deadline }) {
            is DtsWaveCarrier.DtsCoreCarrier -> throw NativeFormatException("DTS carrier requires compressed decoder")
            is DtsWaveCarrier.Indeterminate -> throw NativeFormatException("DTS carrier indeterminate: ${verdict.reason}")
            is DtsWaveCarrier.Corrupt -> throw NativeFormatException("Invalid DTS carrier window")
            is DtsWaveCarrier.NoCarrierFoundInWindow -> Unit
        }
        cursor.verifyRawEvidence(deadline, admission = true); active()
        if (stock) return null
        return Riff64PcmInput(owner, evidence, request.cancelled) { active(); cursor.verifyRawEvidence(); active() }
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class Riff64PcmInput(private val owner: OwnedLocalInputLease, private val evidence: Riff64HeaderScan.Evidence,
    private val cancelledByHost: () -> Boolean, private val verifyHeaders: () -> Unit) : PreparedNativeAudioInput {
    private val receipt = owner.resourceReceipt(); private val width = evidence.bits / 8; private val align = evidence.channels * width
    private val kind = if (evidence.floating) NativePcmNumericKind.IEEE_FLOAT32 else NativePcmNumericKind.SIGNED_MSB_INT32
    private val layout = evidence.waveMask?.takeIf { evidence.channels > 2 }?.let { PcmLayouts.fromAndroidMask(it * 4, PcmLayoutEvidence.WAVE_HEADER) }
    override val descriptor = NativeBackendDescriptor("riff64-pcm", evidence.container, "audio/wav", evidence.rate, evidence.channels,
        if (evidence.floating) 32 else evidence.bits, evidence.frames, kind, null, false, "source_pcm_exact", "wave_header_order", 0,
        if (layout == null) (1..evidence.channels).toList() else emptyList(), origin = "WAVE64", sourcePrecisionBits = if (evidence.floating) null else evidence.bits,
        seekMethod = "POSITIONAL_PCM", requiresActivation = true, pcmLayout = layout)
        .also { if (!evidence.floating) it.markOriginalIntegerPrecision() }
    @Volatile private var cancelled = false
    private var active = false; private var frame = 0L; private var epoch = 0L
    private fun checkOwner() { if (cancelled || cancelledByHost() || owner.isCancelled()) throw IOException("WAVE source cancelled"); owner.validateIdentity(); if (owner.resourceReceipt() != receipt) throw SourceChangedException("WAVE owner changed") }
    override fun activate() { checkOwner(); check(!active); active = true }
    override fun retireDecoder() { active = false }
    override fun reprepare() = activate()
    override fun cancel() { cancelled = true }
    override fun close() { active = false }
    override fun seek(targetFrame: Long, nextEpoch: Long): NativeSeekResult {
        if (!active || targetFrame !in 0..evidence.frames || nextEpoch < 0) throw IOException("WAVE seek range")
        checkOwner(); verifyHeaders(); checkOwner(); frame = targetFrame; epoch = nextEpoch
        return NativeSeekResult(epoch, frame, frame == evidence.frames, "POSITIONAL_PCM")
    }
    override fun next(): NativeNormalizedBlock? {
        checkOwner(); if (!active) throw IOException("WAVE input inactive"); if (frame == evidence.frames) return null
        val count = minOf(2048L, evidence.frames - frame).toInt(); val raw = ByteArray(Math.multiplyExact(count, align))
        val offset = Math.addExact(evidence.dataOffset, Math.multiplyExact(frame, align.toLong())); var read = 0
        while (read < raw.size) { val n = owner.readAt(offset + read, raw, read, raw.size - read); checkOwner(); if (n <= 0 || n > raw.size - read) throw IOException("WAVE samples truncated"); read += n }
        val first = frame; frame += count
        return NativeNormalizedBlock(epoch, first, count, kind, normalizeRiff64Pcm(raw, evidence), evidence.channels,
            NativeSpanProof.RenderedEngineSpan(first, count), layout?.descriptorRevision)
    }
}

internal fun normalizeRiff64Pcm(raw: ByteArray, evidence: Riff64HeaderScan.Evidence): ByteArray {
    val width = evidence.bits / 8
    require(raw.size % width == 0)
    val data = ByteBuffer.allocate(Math.multiplyExact(raw.size / width, 4)).order(ByteOrder.LITTLE_ENDIAN)
    repeat(raw.size / width) { sample ->
        val base = sample * width
        var value = 0
        repeat(width) { byte -> value = value or ((raw[base + byte].toInt() and 255) shl (byte * 8)) }
        if (!evidence.floating) value = if (evidence.bits == 8) (value xor 128) shl 24 else value shl (32 - evidence.bits)
        else if (value and 0x7f800000 == 0x7f800000) throw IOException("Nonfinite WAVE float")
        data.putInt(value)
    }
    return data.array()
}
