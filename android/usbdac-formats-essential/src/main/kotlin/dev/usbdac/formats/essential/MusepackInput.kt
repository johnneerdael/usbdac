package dev.usbdac.formats.essential

import androidx.media3.common.C
import dev.usbdac.media3.NativePcmNumericKind
import dev.usbdac.player.PlaybackRetirementRegistry
import dev.usbdac.player.PlaybackRetirementRegistryConsumer
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32

/** Bounded SV8 stream header inspected on the same host-owned prefix. */
internal object Musepack8Header {
    data class Evidence(val rate: Int, val channels: Int, val samples: Long, val silence: Long)

    fun inspect(bytes: ByteArray): Evidence? {
        if (bytes.size < 12 || !bytes.copyOfRange(0, 4).contentEquals(byteArrayOf(0x4d, 0x50, 0x43, 0x4b))) return null
        var offset = 4
        fun size(): Long {
            var result = 0L
            repeat(9) {
                if (offset >= bytes.size) throw IOException("Musepack header truncated")
                val value = bytes[offset++].toInt() and 255
                if (result > (Long.MAX_VALUE ushr 7)) throw IOException("Musepack size overflow")
                result = (result shl 7) or (value and 127).toLong()
                if (value and 128 == 0) return result
            }
            throw IOException("Musepack size too long")
        }
        return try {
            repeat(32) {
                if (offset + 3 > bytes.size) return null
                val start = offset
                val key = String(bytes, offset, 2, Charsets.US_ASCII)
                offset += 2
                val total = size()
                val header = offset - start
                if (total < header || total > Int.MAX_VALUE || total > bytes.size.toLong() - start) return null
                val end = start + total.toInt()
                if (key == "SH") {
                    if (end - offset < 7) return null
                    val expected = ByteBuffer.wrap(bytes, offset, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xffffffffL
                    val actual = CRC32().apply { update(bytes, offset + 4, end - offset - 4) }.value
                    if (expected != actual) return null
                    offset += 4
                    if (bytes[offset++].toInt() and 255 != 8) return null
                    val samples = size()
                    val silence = size()
                    if (offset + 2 > end || silence >= samples || silence > 0xffffffffL - 481 ||
                        samples > Long.MAX_VALUE - 481 - 1151) return null
                    val first = bytes[offset].toInt() and 255
                    val second = bytes[offset + 1].toInt() and 255
                    val rateIndex = first ushr 5
                    val rates = intArrayOf(44100, 48000, 37800, 32000)
                    val channels = (second ushr 4) + 1
                    if (rateIndex !in rates.indices || channels !in 1..2) return null
                    return Evidence(rates[rateIndex], channels, samples, silence)
                }
                if (key == "AP" || key == "SE") return null
                offset = end
            }
            null
        } catch (_: IOException) { null }
    }
}

/** Reference SV8 is registered only after the private end receipt receives review. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class MusepackRegistration : NativeAudioBackendRegistration, NativeHostBackendRegistration {
    override val id = "musepack-reference"
    override fun requiredPrefixBytes(prefix: ByteArray): Int =
        when {
            prefix.size >= 4 && String(prefix, 0, 4, Charsets.US_ASCII) == "MPCK" -> maxOf(prefix.size, 8192)
            prefix.size >= 3 && String(prefix, 0, 3, Charsets.US_ASCII) == "MP+" -> maxOf(prefix.size, 24)
            else -> prefix.size
        }
    override fun recognizes(prefix: ByteArray): Boolean =
        Musepack8Header.inspect(prefix) != null || Musepack7ReferenceHeader.inspect(prefix) != null

    override fun prepare(request: NativeBackendRequest): PreparedNativeAudioInput {
        val host = OwnedHostInput(request.input, request.cancelled)
        val prefix = ByteArray(minOf(host.size(), 8192).toInt())
        var read = 0
        while (read < prefix.size) {
            val count = host.read(prefix, read, prefix.size - read)
            if (count <= 0) throw IOException("Musepack source truncated")
            read += count
        }
        val sv8 = Musepack8Header.inspect(prefix)
        val sv7 = if (sv8 == null) Musepack7ReferenceHeader.inspect(prefix) else null
        if (sv8 == null && sv7 == null) throw NativeBackendFailure("profile_unqualified", false)
        host.seek(0)
        return if (sv8 != null) MusepackInput(host, sv8) else Musepack7ReferenceInput(host, checkNotNull(sv7))
    }

    override fun prepareHost(request: NativeHostBackendRequest): PreparedNativeAudioInput {
        val prefix = request.prefix()
        val sv8 = Musepack8Header.inspect(prefix)
        if (sv8 != null) return MusepackInput(request.input, sv8)
        val sv7 = Musepack7ReferenceHeader.inspect(prefix) ?: throw NativeBackendFailure("profile_unqualified", false)
        return Musepack7ReferenceInput(request.input, sv7)
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class MusepackInput(private val host: NativeHostInput, private val source: Musepack8Header.Evidence) :
    PreparedNativeAudioInput, PlaybackRetirementRegistryConsumer {
    private val contexts = NativeContextScope()
    override fun bindPlaybackRetirement(registry: PlaybackRetirementRegistry) = contexts.bindPlaybackRetirement(registry)
    private val total = source.samples - source.silence
    override val descriptor = NativeBackendDescriptor("musepack-reference", "Musepack SV8", "audio/x-musepack",
        source.rate, source.channels, 32, total, NativePcmNumericKind.IEEE_FLOAT32, null, false,
        "lossy_decoded_float", "musepack_channel_order", 0, (1..source.channels).toList(),
        origin = "MUSEPACK_SV8_CANONICAL", sourcePrecisionBits = null, engineVersion = "libmpcdec-r475",
        seekMethod = if (host.access() == NativeHostAccess.STABLE_POSITIONAL) "BOUNDED_REPLAY" else "UNAVAILABLE", requiresActivation = true)
    private var session: MusepackNativeSession? = null
    private var emitted = 0L
    private var epoch = 0L
    private var pending: NativeNormalizedBlock? = null
    private var ended = false
    private var replayDeadline = 0L
    private var replayBytes = 0L
    @Volatile private var cancelled = false
    private val meteredHost = object : NativeHostInput by host {
        override fun isCancelled(): Boolean = cancelled || host.isCancelled()
        override fun read(destination: ByteArray, offset: Int, count: Int): Int {
            if (replayDeadline != 0L && android.os.SystemClock.elapsedRealtime() > replayDeadline)
                throw IOException("Musepack seek replay deadline")
            val read = host.read(destination, offset, count)
            if (replayDeadline != 0L && read > 0) {
                replayBytes = Math.addExact(replayBytes, read.toLong())
                if (replayBytes > 32L * 1024 * 1024) throw IOException("Musepack seek replay byte budget")
            }
            return read
        }
    }

    private fun active() {
        if (cancelled || host.isCancelled()) throw IOException("Musepack source cancelled")
    }

    override fun activate() {
        active()
        check(session == null)
        val created = MusepackNativeSession.open(meteredHost, contexts.registry)
        try {
            val info = created.info()
            if (info.version != 8 || info.sampleRate != source.rate || info.channels != source.channels ||
                info.declaredSamples != source.samples || info.beginningSilence != source.silence) throw IOException("Musepack source header changed")
            active()
            session = created
        } catch (failure: Throwable) {
            try { created.close() } catch (close: Throwable) { failure.addSuppressed(close) }
            throw failure
        }
    }

    override fun next(): NativeNormalizedBlock? {
        active()
        if (ended) return null
        pending?.let { pending = null; return it }
        repeat(4096) {
            val samples = checkNotNull(session) { "Musepack decoder inactive" }.decode()
            active()
            if (samples == null) {
                if (emitted != total) throw IOException("Musepack decoded interval incomplete")
                ended = true
                return null
            }
            if (samples.size % source.channels != 0) throw IOException("Musepack channel geometry")
            val count = samples.size / source.channels
            if (count == 0) return@repeat
            if (count.toLong() > total - emitted) throw IOException("Musepack output exceeds declared interval")
            val pcm = ByteBuffer.allocate(samples.size * 4).order(ByteOrder.LITTLE_ENDIAN)
            samples.forEach { pcm.putFloat(it) }
            val first = emitted
            emitted += count
            return NativeNormalizedBlock(epoch, first, count, NativePcmNumericKind.IEEE_FLOAT32,
                pcm.array(), source.channels, NativeSpanProof.RenderedEngineSpan(first, count))
        }
        throw IOException("Musepack produced no output within the frame budget")
    }

    override fun seek(targetFrame: Long, nextEpoch: Long): NativeSeekResult {
        if (targetFrame !in 0..total || nextEpoch < 0) throw IOException("Musepack seek range")
        if (host.access() != NativeHostAccess.STABLE_POSITIONAL)
            throw NativeBackendFailure("seek_unavailable_source_access", false)
        retireDecoder()
        host.seek(0)
        epoch = nextEpoch
        emitted = 0
        ended = false
        pending = null
        if (targetFrame == total) {
            emitted = total
            ended = true
            return NativeSeekResult(epoch, total, true, "BOUNDED_REPLAY")
        }
        replayBytes = 0
        replayDeadline = android.os.SystemClock.elapsedRealtime() + 2000
        try {
            activate()
            while (true) {
                if (android.os.SystemClock.elapsedRealtime() > replayDeadline) throw IOException("Musepack seek replay deadline")
                val block = next() ?: return NativeSeekResult(epoch, emitted, true, "BOUNDED_REPLAY")
                val end = block.sourceFrameStart + block.frameCount
                if (targetFrame < end) {
                    val skip = (targetFrame - block.sourceFrameStart).toInt()
                    val data = block.bytes().apply { position(skip * source.channels * 4) }
                    val payload = ByteArray(data.remaining()).also(data::get)
                    pending = NativeNormalizedBlock(epoch, targetFrame, block.frameCount - skip,
                        NativePcmNumericKind.IEEE_FLOAT32, payload, source.channels,
                        NativeSpanProof.RenderedEngineSpan(targetFrame, block.frameCount - skip))
                    return NativeSeekResult(epoch, targetFrame, false, "BOUNDED_REPLAY")
                }
            }
        } finally { replayDeadline = 0 }
    }

    override fun retireDecoder() { session?.close(); session = null; pending = null }
    override fun reprepare() {
        if (host.access() != NativeHostAccess.STABLE_POSITIONAL) throw IOException("Musepack one-pass source cannot rewind")
        host.seek(0); emitted = 0; ended = false; pending = null; activate()
    }
    override fun cancel() { cancelled = true }
    override fun close() = retireDecoder()
}
