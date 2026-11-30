package dev.usbdac.formats.essential

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/** Front-loaded, final-mdat receipt on one committed sequential host. */
internal class ForwardSurroundContainerReceipt(
    val sourceAttempt: String,
    val declaredLength: Long,
    val trackId: Long,
    val timescale: Long,
    val identityTimeline: Boolean,
    val sampleEntry: String,
    val codec: String,
    val nominalRate: Int?,
    config: ByteArray,
    prefixDigest: ByteArray,
) {
    private val savedConfig = config.copyOf()
    private val savedDigest = prefixDigest.copyOf()
    fun configuration(): ByteArray = savedConfig.copyOf()
    fun metadataPrefixDigest(): ByteArray = savedDigest.copyOf()
}

internal data class ForwardSurroundContainerSource(val receipt: ForwardSurroundContainerReceipt, val packets: IsoBmffPacketReader)

/**
 * Inspects only a complete front-loaded prefix whose final mdat reaches the
 * declared source end. The committed packet reader rechecks that exact prefix.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal object IsoBmffForwardAdmission {
    fun inspectSurround(request: NativeHostBackendRequest, nowMillis: () -> Long, deadlineMillis: Long): ForwardSurroundContainerSource? {
        val prefix = request.prefix(); val host = request.input; val declaredLength = host.size(); val attempt = request.attemptToken
        if (prefix.size !in 8..1048576 || declaredLength < prefix.size || attempt.isBlank() || attempt.length > 128) return null
        var offset = 0L; var metadataEnd = -1; var headerCount = 0
        while (offset < declaredLength) {
            if (++headerCount > 64) return null
            if (host.isCancelled() || nowMillis() > deadlineMillis) throw IOException("Forward movie admission cancelled")
            if (offset > prefix.size - 8) return null
            val at = offset.toInt()
            val header = ByteBuffer.wrap(prefix, at, 8).order(ByteOrder.BIG_ENDIAN)
            val raw = header.int.toLong() and 0xffffffffL
            val type = String(prefix, at + 4, 4, Charsets.US_ASCII)
            val headerBytes = if (raw == 1L) 16 else 8
            if (offset + headerBytes > prefix.size) return null
            val size = when (raw) {
                0L -> declaredLength - offset
                1L -> ByteBuffer.wrap(prefix, at + 8, 8).order(ByteOrder.BIG_ENDIAN).long
                else -> raw
            }
            if (size < headerBytes || size > declaredLength - offset) throw IOException("Forward movie extent")
            if (type == "mdat") {
                if (offset + size != declaredLength) return null
                metadataEnd = at + headerBytes
                break
            }
            if (offset + size > prefix.size) return null
            offset += size
        }
        if (metadataEnd < 0) return null
        val cursor = ContainerHeaderCursor(declaredLength, { position, destination, destinationOffset, count ->
            if (position < 0 || position > prefix.size || count.toLong() > prefix.size - position) -1
            else { prefix.copyInto(destination, destinationOffset, position.toInt(), position.toInt() + count); count }
        }, { if (host.isCancelled()) throw IOException("Forward movie admission cancelled") }, nowMillis, deadlineMillis)
        val result = try { IsoBmffAudioAdmission.inspect(cursor) }
            catch (_: ContainerHeaderCursor.Limit) { return null }
            catch (_: UnsupportedIsoAudioMovieException) { return null }
        if (result is IsoBmffAudioAdmission.Result.Protected) throw dev.usbdac.player.SourceProtectionException(result.reason)
        val ledger = (result as? IsoBmffAudioAdmission.Result.SurroundQualified)?.ledger ?: return null
        var previousEnd = metadataEnd.toLong()
        for (packet in ledger.packets) {
            if (packet.offset < previousEnd || packet.offset - previousEnd > 1048576) return null
            previousEnd = Math.addExact(packet.offset, packet.size.toLong())
        }
        val admittedPrefix = prefix.copyOf(metadataEnd)
        val receipt = ForwardSurroundContainerReceipt(attempt, declaredLength, ledger.trackId, ledger.timescale, ledger.identityTimeline,
            ledger.config.sampleEntry, ledger.config.codec, ledger.config.sampleRate, ledger.config.bytes(), MessageDigest.getInstance("SHA-256").digest(admittedPrefix))
        val packets = ForwardIsoBmffPacketSource(host, ledger.timescale, ledger.config.bytes(), ledger.packets, admittedPrefix)
        return ForwardSurroundContainerSource(receipt, packets)
    }
}
