package dev.usbdac.formats.essential

import androidx.media3.common.C
import dev.usbdac.media3.NativePcmNumericKind
import dev.usbdac.player.PlaybackRetirementRegistry
import dev.usbdac.player.PlaybackRetirementRegistryConsumer
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** SV7 fields are in little-endian words after the stream signature. */
internal object Musepack7ReferenceHeader {
    data class Evidence(val rate: Int, val codedFrames: Long, val trueGapless: Boolean, val declaredSamples: Long)
    fun inspect(bytes: ByteArray): Evidence? {
        if (bytes.size < 24 || bytes[0] != 'M'.code.toByte() || bytes[1] != 'P'.code.toByte() ||
            bytes[2] != '+'.code.toByte() || (bytes[3].toInt() and 15) != 7) return null
        val frameCount = ByteBuffer.wrap(bytes, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xffffffffL
        if (frameCount == 0L) return null
        val rate = intArrayOf(44100, 48000, 37800, 32000)[bytes[10].toInt() and 3]
        val flags = ByteBuffer.wrap(bytes, 20, 4).order(ByteOrder.LITTLE_ENDIAN).int
        val trueGapless = flags ushr 31 == 1
        val last = (flags ushr 20) and 2047
        if (last > 1152) return null
        val samples = if (trueGapless) (frameCount - 1) * 1152 + if (last == 0) 1152 else last
            else frameCount * 1152 - 481
        if (samples <= 0) return null
        return Evidence(rate, frameCount, trueGapless, samples)
    }
}

/** SV7 output stays bounded until its final encoded count is read and checked. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class Musepack7ReferenceInput(private val host: NativeHostInput, private val source: Musepack7ReferenceHeader.Evidence) :
    PreparedNativeAudioInput, PlaybackRetirementRegistryConsumer {
    private val contexts = NativeContextScope()
    override fun bindPlaybackRetirement(registry: PlaybackRetirementRegistry) = contexts.bindPlaybackRetirement(registry)
    private val maximum = source.codedFrames * 1152
    override val descriptor = NativeBackendDescriptor("musepack-reference", "Musepack SV7", "audio/x-musepack",
        source.rate, 2, 32, if (source.trueGapless) C.TIME_UNSET else source.declaredSamples,
        NativePcmNumericKind.IEEE_FLOAT32, null, false, "lossy_decoded_float", "musepack_channel_order", 0, listOf(1, 2),
        length = if (source.trueGapless) NativeBackendLength.RenderBounded(maximum) else NativeBackendLength.ExactKnown(source.declaredSamples),
        origin = "MUSEPACK_SV7_NO_TAG", sourcePrecisionBits = null, engineVersion = "libmpcdec-r475",
        seekMethod = if (host.access() == NativeHostAccess.STABLE_POSITIONAL) "BOUNDED_REPLAY" else "UNAVAILABLE", requiresActivation = true)
    private var session: MusepackNativeSession? = null
    private var emitted = 0L
    private var epoch = 0L
    private var pending: NativeNormalizedBlock? = null
    private var ended = false
    private var verifiedEnd: Long? = null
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
    private fun active() { if (cancelled || host.isCancelled()) throw IOException("Musepack source cancelled") }
    override fun activate() {
        active(); check(session == null)
        val created = MusepackNativeSession.open(meteredHost, contexts.registry)
        try {
            val info = created.info()
            if (info.version != 7 || info.sampleRate != source.rate || info.channels != 2 ||
                info.trueGapless != source.trueGapless || info.declaredSamples != source.declaredSamples || info.beginningSilence != 0L)
                throw IOException("Musepack source header changed")
            active(); session = created
        } catch (failure: Throwable) {
            try { created.close() } catch (close: Throwable) { failure.addSuppressed(close) }
            throw failure
        }
    }
    override fun next(): NativeNormalizedBlock? {
        active(); if (ended) return null
        pending?.let { pending = null; return it }
        repeat(4096) {
            val samples = checkNotNull(session) { "Musepack decoder inactive" }.decode()
            active()
            if (samples == null) {
                if (!source.trueGapless && emitted != source.declaredSamples) throw IOException("Musepack decoded interval incomplete")
                ended = true; verifiedEnd = emitted; return null
            }
            if (samples.size % 2 != 0) throw IOException("Musepack channel geometry")
            val count = samples.size / 2
            if (count == 0) return@repeat
            if (count.toLong() > maximum - emitted) throw IOException("Musepack output exceeds frame bound")
            val pcm = ByteBuffer.allocate(samples.size * 4).order(ByteOrder.LITTLE_ENDIAN)
            samples.forEach { pcm.putFloat(it) }
            val first = emitted; emitted += count
            return NativeNormalizedBlock(epoch, first, count, NativePcmNumericKind.IEEE_FLOAT32, pcm.array(), 2,
                NativeSpanProof.RenderedEngineSpan(first, count))
        }
        throw IOException("Musepack produced no output within the frame budget")
    }
    override fun seek(targetFrame: Long, nextEpoch: Long): NativeSeekResult {
        if (targetFrame < 0 || nextEpoch < 0) throw IOException("Musepack seek range")
        if (host.access() != NativeHostAccess.STABLE_POSITIONAL) throw NativeBackendFailure("seek_unavailable_source_access", false)
        retireDecoder(); host.seek(0); epoch = nextEpoch; emitted = 0; ended = false; pending = null
        verifiedEnd?.let { endpoint ->
            if (targetFrame >= endpoint) {
                emitted = endpoint; ended = true
                return NativeSeekResult(epoch, endpoint, true, "BOUNDED_REPLAY")
            }
        }
        if (!source.trueGapless && targetFrame >= source.declaredSamples) {
            emitted = source.declaredSamples; ended = true
            return NativeSeekResult(epoch, emitted, true, "BOUNDED_REPLAY")
        }
        replayBytes = 0; replayDeadline = android.os.SystemClock.elapsedRealtime() + 2000
        try {
            activate()
            while (true) {
                if (android.os.SystemClock.elapsedRealtime() > replayDeadline) throw IOException("Musepack seek replay deadline")
                val block = next() ?: return NativeSeekResult(epoch, emitted, true, "BOUNDED_REPLAY")
                val end = block.sourceFrameStart + block.frameCount
                if (targetFrame < end) {
                    val skip = (targetFrame - block.sourceFrameStart).toInt()
                    val data = block.bytes().apply { position(skip * 8) }
                    val payload = ByteArray(data.remaining()).also(data::get)
                    pending = NativeNormalizedBlock(epoch, targetFrame, block.frameCount - skip,
                        NativePcmNumericKind.IEEE_FLOAT32, payload, 2, NativeSpanProof.RenderedEngineSpan(targetFrame, block.frameCount - skip))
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
