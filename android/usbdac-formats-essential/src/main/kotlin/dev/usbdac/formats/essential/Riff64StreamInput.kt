package dev.usbdac.formats.essential

import dev.usbdac.media3.NativePcmNumericKind
import dev.usbdac.media3.PcmLayoutEvidence
import dev.usbdac.media3.PcmLayouts
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Sequential PCM stays on the committed host lease and never reopens a URI. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class Riff64StreamInput(
    private val host: NativeHostInput,
    private val evidence: Riff64HeaderScan.Evidence,
    private val prefix: ByteArray,
    private val containerLength: Long,
) : PreparedNativeAudioInput {
    private val width = evidence.bits / 8
    private val align = evidence.channels * width
    private val numeric = if (evidence.floating) NativePcmNumericKind.IEEE_FLOAT32 else NativePcmNumericKind.SIGNED_MSB_INT32
    private val layout = evidence.waveMask?.takeIf { evidence.channels > 2 }
        ?.let { PcmLayouts.fromAndroidMask(Math.multiplyExact(it, 4), PcmLayoutEvidence.WAVE_HEADER) }
    override val descriptor = NativeBackendDescriptor("riff64-pcm", evidence.container, "audio/wav", evidence.rate, evidence.channels,
        evidence.bits, evidence.frames, numeric, null, false, "source_pcm_exact", "wave_header_order", 0,
        if (layout == null) (1..evidence.channels).toList() else emptyList(), origin = "WAVE64",
        sourcePrecisionBits = if (evidence.floating) null else evidence.bits, seekMethod = "UNAVAILABLE",
        requiresActivation = true, pcmLayout = layout)
    private var retained = ByteArray(0)
    private var retainedOffset = 0
    private var frame = 0L
    private var position = 0L
    private var active = false
    private var complete = false
    @Volatile private var cancelled = false

    private fun checkActive() {
        if (cancelled || host.isCancelled()) throw IOException("WAVE stream cancelled")
    }
    private fun readFully(destination: ByteArray) {
        var offset = 0
        while (offset < destination.size) {
            checkActive()
            val count = if (retainedOffset < retained.size) {
                val n = minOf(destination.size - offset, retained.size - retainedOffset)
                retained.copyInto(destination, offset, retainedOffset, retainedOffset + n)
                retainedOffset += n
                n
            } else host.read(destination, offset, destination.size - offset)
            checkActive()
            if (count <= 0 || count > destination.size - offset) throw IOException("WAVE stream truncated")
            offset += count
            position = Math.addExact(position, count.toLong())
        }
    }
    override fun activate() {
        checkActive(); check(!active)
        val actual = ByteArray(prefix.size)
        readFully(actual)
        if (!actual.contentEquals(prefix)) throw SourceChangedException("WAVE stream prefix changed")
        val start = Math.toIntExact(evidence.dataOffset)
        retained = actual.copyOfRange(start, actual.size)
        retainedOffset = 0
        position = evidence.dataOffset
        active = true
    }
    override fun retireDecoder() { active = false; retained = ByteArray(0) }
    override fun reprepare() { throw IOException("WAVE one-pass source cannot rewind") }
    override fun cancel() { cancelled = true }
    override fun close() = retireDecoder()
    override fun seek(targetFrame: Long, nextEpoch: Long): NativeSeekResult =
        throw NativeBackendFailure("seek_unavailable_source_access", false)

    override fun next(): NativeNormalizedBlock? {
        checkActive(); if (!active) throw IOException("WAVE input inactive")
        if (frame == evidence.frames) {
            if (!complete) { finishContainer(); complete = true }
            return null
        }
        val count = minOf(2048L, evidence.frames - frame).toInt()
        val raw = ByteArray(Math.multiplyExact(count, align))
        readFully(raw)
        val first = frame; frame += count
        return NativeNormalizedBlock(0, first, count, numeric, normalizeRiff64Pcm(raw, evidence), evidence.channels,
            NativeSpanProof.RenderedEngineSpan(first, count), layout?.descriptorRevision)
    }
    private fun finishContainer() {
        val wave64 = evidence.container == "W64"
        val dataTotal = Math.addExact(evidence.dataBytes, if (wave64) 24 else 8)
        var padding = if (wave64) (8 - dataTotal % 8) % 8 else evidence.dataBytes and 1
        if (position != Math.addExact(evidence.dataOffset, evidence.dataBytes) ||
            position > containerLength || padding > containerLength - position) throw IOException("Invalid WAVE data extent")
        val scratch = ByteArray(8192)
        fun skip(bytes: Long) {
            var remaining = bytes
            while (remaining > 0) {
                val n = minOf(remaining, scratch.size.toLong()).toInt()
                readFully(if (n == scratch.size) scratch else ByteArray(n))
                remaining -= n
            }
        }
        skip(padding)
        var chunks = 0
        while (position < containerLength) {
            if (++chunks > 256) throw IOException("WAVE trailing chunk limit")
            val size = if (wave64) 24 else 8
            if (containerLength - position < size) throw IOException("Truncated WAVE trailing chunk")
            val header = ByteArray(size); readFully(header)
            val id = String(header, 0, 4, Charsets.US_ASCII)
            if (if (wave64) Riff64HeaderScan.isWave64Data(header) else id == "data")
                throw IOException("Multiple WAVE data chunks unsupported")
            if (if (wave64) Riff64HeaderScan.isWave64Format(header) else id == "fmt ")
                throw IOException("Multiple WAVE format chunks unsupported")
            val raw = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
            val total = if (wave64) raw.getLong(16) else Math.addExact(8, raw.getInt(4).toLong() and 0xffffffffL)
            if (total < size || total - size > containerLength - position) throw IOException("Invalid WAVE trailing chunk extent")
            padding = if (wave64) (8 - total % 8) % 8 else (total - size) and 1
            if (padding > containerLength - position - (total - size)) throw IOException("Invalid WAVE trailing padding")
            skip(total - size + padding)
        }
    }
}
