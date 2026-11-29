package dev.usbdac.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.drm.DrmSession
import androidx.media3.exoplayer.source.SampleStream
import java.io.IOException
import java.nio.ByteBuffer

internal enum class PlatformHandoffReason { PROTECTED_FORMAT, ENCRYPTED_SAMPLE, WAITING_FOR_KEYS }

/** Identity belongs to exactly one stream and one protected boundary. */
internal class PlatformHandoffPending internal constructor(
    internal val owner: Any,
    val revision: Long,
    val reason: PlatformHandoffReason,
    val nextSampleTimeUs: Long?,
    val lastClearSampleTimeUs: Long?,
)

/** One same-source protected boundary and at most one platform-only sample. */
@OptIn(UnstableApi::class)
internal class LatePlatformHandoffGate(private val child: SampleStream) {
    private class TransitBuffer : DecoderInputBuffer(BUFFER_REPLACEMENT_MODE_DISABLED) {
        override fun ensureSpaceForWrite(length: Int) {
            val current = data
            val position = current?.position() ?: 0
            if (length < 0 || length > MAX_SAMPLE_BYTES - position)
                throw DecoderInputBuffer.InsufficientCapacityException(data?.capacity() ?: 0, length)
            val required = position + length
            if (current != null && current.capacity() >= required) return
            var capacity = maxOf(current?.capacity() ?: 0, 4096)
            while (capacity < required) capacity = minOf(MAX_SAMPLE_BYTES, capacity * 2)
            val replacement = ByteBuffer.allocateDirect(capacity)
            current?.duplicate()?.apply { flip() }?.let(replacement::put)
            data = replacement
        }
        override fun resetSupplementalData(length: Int) {
            if (length < 0 || length > MAX_SAMPLE_BYTES - (data?.position() ?: 0))
                throw DecoderInputBuffer.InsufficientCapacityException(supplementalData?.capacity() ?: 0, length)
            super.resetSupplementalData(length)
        }
        fun allFlags(): Int {
            var flags = 0
            for (bit in 0 until 32) {
                val mask = 1 shl bit
                if (getFlag(mask)) flags = flags or mask
            }
            return flags
        }
    }

    private val probeHolder = FormatHolder()
    private val probe = DecoderInputBuffer.newNoDataInstance()
    private val transit by lazy { TransitBuffer() }
    private var pendingFormat: Format? = null
    private var pendingSession: DrmSession? = null
    private var pendingFormatNeedsAcknowledgment = false
    private var deliveredSession: DrmSession? = null
    private var transitOccupied = false
    private var transitConsumed = false
    private var marker: PlatformHandoffPending? = null
    private var revision = 0L
    private var platformClaimed = false
    private var platformFormatRequired = false
    private var lastClearSampleTimeUs: Long? = null

    fun pending(): PlatformHandoffPending? = marker.takeUnless { platformClaimed }

    /** A retained format or sample must be delivered before the source can advance. */
    fun canSkipPlatform(): Boolean = (marker == null || platformClaimed) && !platformFormatRequired &&
        pendingFormat == null && !transitOccupied

    fun claim(expected: PlatformHandoffPending): Boolean {
        if (expected !== marker || expected.owner !== this || platformClaimed) return false
        platformClaimed = true
        platformFormatRequired = true
        return true
    }

    fun reset() {
        pendingSession?.release(null); pendingSession = null; pendingFormat = null; pendingFormatNeedsAcknowledgment = false
        deliveredSession?.release(null); deliveredSession = null
        if (transitOccupied && transit.isEncrypted) clearProtectedTransit(transit)
        transitOccupied = false; transitConsumed = false; marker = null; platformClaimed = false
        platformFormatRequired = false; lastClearSampleTimeUs = null
        probeHolder.clear(); probe.clear()
    }

    private fun retain(holder: FormatHolder, needsAcknowledgment: Boolean) {
        val format = holder.format ?: throw IOException("Missing source format")
        val session = holder.drmSession
        session?.acquire(null)
        pendingSession?.release(null)
        pendingFormat = format; pendingSession = session; pendingFormatNeedsAcknowledgment = needsAcknowledgment
        holder.clear()
    }

    private fun protected(format: Format?, session: DrmSession?): Boolean =
        format?.drmInitData != null || (format != null && format.cryptoType != C.CRYPTO_TYPE_NONE) || session != null

    private fun barrier(reason: PlatformHandoffReason, timeUs: Long? = null) {
        if (marker == null) marker = PlatformHandoffPending(this, Math.addExact(revision, 1L).also { revision = it }, reason, timeUs, lastClearSampleTimeUs)
    }

    private fun format(holder: FormatHolder, flags: Int, clearConsumer: Boolean): Int {
        if (flags and SampleStream.FLAG_PEEK == 0 && pendingFormatNeedsAcknowledgment) {
            // REQUIRE_FORMAT asks the exact source to acknowledge its current
            // format. If a nonconforming source returns a sample, capture it
            // intact rather than letting OMIT discard an unexpected payload.
            // The one transit slot can already own an encrypted sample from a
            // splice. A flags-only buffer makes an unexpected sample fail its
            // capacity check before the source advances, preserving that slot.
            val scratch: DecoderInputBuffer = if (transitOccupied) probe else transit
            scratch.clear(); probeHolder.clear()
            val result = child.readData(probeHolder, scratch, SampleStream.FLAG_REQUIRE_FORMAT)
            if (result == C.RESULT_FORMAT_READ) {
                retain(probeHolder, needsAcknowledgment = false)
                if (clearConsumer && protected(pendingFormat, pendingSession)) {
                    barrier(PlatformHandoffReason.PROTECTED_FORMAT)
                    return C.RESULT_NOTHING_READ
                }
                if (platformClaimed && transitOccupied && transit.isEncrypted && !protected(pendingFormat, pendingSession))
                    throw PlatformDrmConfigurationException("Protected sample lacks a platform DRM format or session")
            } else if (result == C.RESULT_BUFFER_READ) {
                if (transitOccupied) throw IOException("Unexpected sample while a transit slot is occupied")
                transitOccupied = true; transitConsumed = true; pendingFormatNeedsAcknowledgment = false
                if (scratch.isEncrypted || scratch.waitingForKeys) {
                    if (!protected(pendingFormat, pendingSession)) {
                        pendingSession?.release(null); pendingSession = null; pendingFormat = null
                    }
                    barrier(if (scratch.isEncrypted) PlatformHandoffReason.ENCRYPTED_SAMPLE else PlatformHandoffReason.WAITING_FOR_KEYS,
                        scratch.timeUs.takeIf { scratch.isEncrypted })
                    return C.RESULT_NOTHING_READ
                }
            } else {
                if (scratch.waitingForKeys) barrier(PlatformHandoffReason.WAITING_FOR_KEYS)
                return C.RESULT_NOTHING_READ
            }
        }
        holder.clear(); holder.format = checkNotNull(pendingFormat); holder.drmSession = pendingSession
        if (flags and SampleStream.FLAG_PEEK == 0) {
            deliveredSession?.release(null); deliveredSession = pendingSession
            pendingSession = null; pendingFormat = null; pendingFormatNeedsAcknowledgment = false
            if (platformClaimed) platformFormatRequired = false
        }
        return C.RESULT_FORMAT_READ
    }

    fun read(holder: FormatHolder, output: DecoderInputBuffer, flags: Int, platform: Boolean): Int {
        deliveredSession?.release(null); deliveredSession = null
        if (marker != null && !platformClaimed) return C.RESULT_NOTHING_READ
        if (platformClaimed || platform) {
            if (platformClaimed && platformFormatRequired && pendingFormat == null) {
                probeHolder.clear(); probe.clear()
                val result = child.readData(probeHolder, probe,
                    SampleStream.FLAG_REQUIRE_FORMAT or SampleStream.FLAG_PEEK or SampleStream.FLAG_OMIT_SAMPLE_DATA)
                if (result != C.RESULT_FORMAT_READ) return C.RESULT_NOTHING_READ
                retain(probeHolder, needsAcknowledgment = true)
                if (!protected(pendingFormat, pendingSession))
                    throw PlatformDrmConfigurationException("Protected sample lacks a platform DRM format or session")
            }
            if (pendingFormat != null) return format(holder, flags, clearConsumer = false)
            if (transitOccupied) return deliverTransit(output, flags)
            return child.readData(holder, output, flags)
        }
        if (pendingFormat != null) return format(holder, flags, clearConsumer = true)
        if (transitOccupied) return deliverTransit(output, flags)

        probeHolder.clear(); probe.clear()
        val preflight = child.readData(probeHolder, probe, SampleStream.FLAG_PEEK or SampleStream.FLAG_OMIT_SAMPLE_DATA)
        if (preflight == C.RESULT_FORMAT_READ) {
            retain(probeHolder, needsAcknowledgment = true)
            if (protected(pendingFormat, pendingSession)) {
                barrier(PlatformHandoffReason.PROTECTED_FORMAT)
                return C.RESULT_NOTHING_READ
            }
            return format(holder, flags, clearConsumer = true)
        }
        if (probe.waitingForKeys) {
            barrier(PlatformHandoffReason.WAITING_FOR_KEYS)
            return C.RESULT_NOTHING_READ
        }
        if (preflight == C.RESULT_BUFFER_READ && probe.isEncrypted) {
            barrier(PlatformHandoffReason.ENCRYPTED_SAMPLE, probe.timeUs)
            return C.RESULT_NOTHING_READ
        }
        if (preflight != C.RESULT_BUFFER_READ) return preflight

        val scratch = transit
        scratch.clear(); probeHolder.clear()
        val actual = child.readData(probeHolder, scratch, flags and SampleStream.FLAG_OMIT_SAMPLE_DATA.inv())
        if (actual == C.RESULT_FORMAT_READ) {
            retain(probeHolder, needsAcknowledgment = flags and SampleStream.FLAG_PEEK != 0)
            if (protected(pendingFormat, pendingSession)) {
                barrier(PlatformHandoffReason.PROTECTED_FORMAT)
                return C.RESULT_NOTHING_READ
            }
            return format(holder, flags, clearConsumer = true)
        }
        if (scratch.waitingForKeys) {
            barrier(PlatformHandoffReason.WAITING_FOR_KEYS)
            return C.RESULT_NOTHING_READ
        }
        if (actual != C.RESULT_BUFFER_READ) return actual
        transitOccupied = true
        transitConsumed = flags and SampleStream.FLAG_PEEK == 0
        if (scratch.isEncrypted) {
            barrier(PlatformHandoffReason.ENCRYPTED_SAMPLE, scratch.timeUs)
            // A peek has not consumed the original sample. Retain it there.
            if (flags and SampleStream.FLAG_PEEK != 0) {
                transitOccupied = false
                clearProtectedTransit(scratch)
            }
            return C.RESULT_NOTHING_READ
        }
        return deliverTransit(output, flags)
    }

    private fun deliverTransit(output: DecoderInputBuffer, flags: Int): Int {
        val source = transit
        output.timeUs = source.timeUs; output.format = source.format; output.waitingForKeys = source.waitingForKeys
        output.setFlags(source.allFlags())
        if (!source.isEndOfStream && flags and SampleStream.FLAG_OMIT_SAMPLE_DATA == 0) {
            source.data?.duplicate()?.apply { flip() }?.let { bytes -> output.ensureSpaceForWrite(bytes.remaining()); checkNotNull(output.data).put(bytes) }
            if (source.hasSupplementalData()) source.supplementalData?.duplicate()?.apply { flip() }?.let { bytes ->
                output.resetSupplementalData(bytes.remaining()); checkNotNull(output.supplementalData).put(bytes)
            }
            if (source.isEncrypted) {
                val crypto = source.cryptoInfo
                output.cryptoInfo.set(crypto.numSubSamples, crypto.numBytesOfClearData?.copyOf() ?: IntArray(crypto.numSubSamples), checkNotNull(crypto.numBytesOfEncryptedData).copyOf(),
                    checkNotNull(crypto.key).copyOf(), checkNotNull(crypto.iv).copyOf(), crypto.mode, crypto.encryptedBlocks, crypto.clearBlocks)
            }
        }
        if (!source.isEncrypted && !source.isEndOfStream && transitConsumed && flags and SampleStream.FLAG_PEEK == 0)
            lastClearSampleTimeUs = source.timeUs
        if (!transitConsumed || flags and SampleStream.FLAG_PEEK == 0) {
            transitOccupied = false
            if (source.isEncrypted) clearProtectedTransit(source)
        }
        return C.RESULT_BUFFER_READ
    }

    private fun clearProtectedTransit(source: TransitBuffer) {
        listOfNotNull(source.data, source.supplementalData).forEach { value ->
            val bytes = value.duplicate().apply { flip() }
            while (bytes.hasRemaining()) bytes.put(0)
        }
        source.cryptoInfo.set(0, IntArray(0), IntArray(0), ByteArray(0), ByteArray(0), 0, 0, 0)
        source.clear()
    }

    companion object { private const val MAX_SAMPLE_BYTES = 8 * 1024 * 1024 }
}

/** The selected platform stream lacks the metadata needed to establish DRM. */
internal class PlatformDrmConfigurationException(message: String) : IOException(message)
