package dev.usbdac.formats.essential

import dev.usbdac.media3.NativePcmNumericKind
import dev.usbdac.player.PlaybackRetirementRegistry
import dev.usbdac.player.PlaybackRetirementRegistryConsumer
import dev.usbdac.sourceio.OwnedLocalInputLease
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayDeque

/** Indexed movie packets remain on the original committed owner and sample clock. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class AmrMovInput(private val owner: OwnedLocalInputLease, private val ledger: IsoBmffAudioAdmission.Ledger,
    private val active: () -> Unit, private val verifyHeaders: () -> Unit) : PreparedNativeAudioInput, PlaybackRetirementRegistryConsumer {
    private val contexts = NativeContextScope()
    override fun bindPlaybackRetirement(registry: PlaybackRetirementRegistry) = contexts.bindPlaybackRetirement(registry)
    private val wide = ledger.rate == 16000
    private val sizes = if (wide) intArrayOf(18, 24, 33, 37, 41, 47, 51, 59, 61, 6, 1, 1, 1, 1, 1, 1)
        else intArrayOf(13, 14, 16, 18, 20, 21, 27, 32, 6, 1, 1, 1, 1, 1, 1, 1)
    private val packetSource = IsoBmffAudioPacketSource(owner, ledger.rate.toLong(), byteArrayOf(),
        ledger.packets.map { IsoBmffAudioPacketLocation(it.position, it.size, it.codedStart, it.codedStart, it.codedFrames.toLong(), 0) },
        ::check, verifyHeaders)
    override val descriptor = NativeBackendDescriptor("ffmpeg-amr-mov", if (wide) "AMR-WB" else "AMR-NB",
        if (wide) "audio/amr-wb" else "audio/3gpp", ledger.rate, 1, 32, ledger.frames,
        NativePcmNumericKind.IEEE_FLOAT32, null, false, "lossy_decoded_float", "amr_mono", 0, listOf(1),
        origin = "AMR_MOV", sourcePrecisionBits = null, engineVersion = "FFmpeg 9.1", seekMethod = "RECREATE_REPLAY", requiresActivation = true)
    private val decoded = ArrayDeque<NativeFloatFrame>()
    private var decoder: NativeDecoder? = null
    private var epoch = 0L; private var packetIndex = 0; private var target = 0L; private var emitted = 0L
    private var received = 0L; private var ended = false; private var eof = false; private var pending: NativeNormalizedBlock? = null
    private var seekDeadline = 0L; private var seekBytes = 0L
    @Volatile private var cancelled = false
    private fun check() {
        if (cancelled || owner.isCancelled()) throw IOException("AMR movie cancelled")
        if (seekDeadline != 0L && android.os.SystemClock.elapsedRealtime() > seekDeadline) throw IOException("AMR movie seek deadline")
        active()
    }
    override fun activate() {
        check(); check(decoder == null)
        val wire = ByteBuffer.allocate(80).order(ByteOrder.LITTLE_ENDIAN).put("UFG2".toByteArray())
            .putInt(NativeDecoder.codecId(if (wide) "amr_wb" else "amr_nb")).putInt(ledger.rate).putInt(1).putInt(32)
            .putInt(1).putInt(ledger.rate).putLong(ledger.frames).putInt(0).putInt(2).putInt(0).putInt(0)
            .putInt(-99).putInt(0).putInt(0).putInt(0).putLong(0).putInt(0).array()
        decoder = NativeDecoder.create(wire, contexts.registry)
    }
    override fun retireDecoder() { decoder?.close(); decoder = null; decoded.clear(); pending = null }
    override fun reprepare() { packetIndex = 0; target = 0; emitted = 0; received = 0; ended = false; eof = false; activate() }
    override fun cancel() { cancelled = true }
    override fun close() = retireDecoder()
    override fun seek(targetFrame: Long, nextEpoch: Long): NativeSeekResult {
        if (targetFrame !in 0..ledger.frames || nextEpoch < 0) throw IOException("AMR movie seek range")
        retireDecoder(); packetSource.verifyForSeek(); epoch = nextEpoch; packetIndex = 0; target = targetFrame
        emitted = targetFrame; received = 0; eof = false; ended = targetFrame == ledger.frames
        if (!ended) {
            seekDeadline = android.os.SystemClock.elapsedRealtime() + 2000; seekBytes = 0
            try {
                activate()
                val block = next() ?: throw IOException("AMR movie seek ended early")
                if (block.sourceFrameStart != targetFrame) throw IOException("AMR movie seek landing")
                pending = block
            } finally { seekDeadline = 0 }
        }
        return NativeSeekResult(epoch, targetFrame, ended, "RECREATE_REPLAY")
    }
    override fun next(): NativeNormalizedBlock? {
        check(); if (ended) return null
        pending?.let { pending = null; return it }
        while (true) {
            while (decoded.isNotEmpty()) {
                val frame = decoded.removeFirst(); val end = Math.addExact(frame.pts, frame.frames.toLong())
                if (frame.pts != received || end > ledger.frames) throw IOException("AMR movie decoded timeline")
                received = end
                val first = maxOf(frame.pts, target)
                if (first >= end) continue
                if (first != emitted) throw IOException("AMR movie discontinuity")
                val count = (end - first).toInt(); val skip = (first - frame.pts).toInt() * 4
                emitted += count
                return NativeNormalizedBlock(epoch, first, count, NativePcmNumericKind.IEEE_FLOAT32,
                    frame.bytes.copyOfRange(skip, skip + count * 4), 1, NativeSpanProof.RenderedEngineSpan(first, count))
            }
            if (eof) { if (received != ledger.frames || emitted != ledger.frames) throw IOException("AMR movie incomplete"); ended = true; return null }
            val packet = ledger.packets.getOrNull(packetIndex++)
            val wire = if (packet == null) null else {
                val bytes = packetSource.read(packetIndex - 1).bytes()
                if (seekDeadline != 0L) {
                    seekBytes = Math.addExact(seekBytes, bytes.size.toLong())
                    if (seekBytes > 32L * 1024 * 1024) throw IOException("AMR movie seek byte budget")
                }
                val header = bytes[0].toInt() and 255; val mode = (header ushr 3) and 15
                if (header and 0x83 != 0 || (wide && mode in 10..13) || (!wide && mode in 9..14) || sizes[mode] != bytes.size)
                    throw IOException("AMR movie sample framing")
                ByteBuffer.allocate(32 + bytes.size).order(ByteOrder.LITTLE_ENDIAN).put("UFP1".toByteArray())
                    .putLong(packet.codedStart).putLong(packet.codedStart).putLong(packet.codedFrames.toLong())
                    .putInt(bytes.size).put(bytes).array()
            }
            val output = checkNotNull(decoder).decode(wire); check()
            if (packet == null) eof = true
            decoded.addAll(parseNativeFloatFrames(output, 1))
        }
    }
}
