package dev.usbdac.formats.essential

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Front-loaded ISO PCM candidates, installed only for an explicitly selected native PCM route. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class SurroundIsoRegistration : NativeAudioBackendRegistration, NativeHostBackendRegistration {
    override val id = "ffmpeg-surround-mov"
    private data class PrefixPlan(val required: Int, val declaredLength: Long?)
    private fun plan(prefix: ByteArray): PrefixPlan? {
        if (!ContainerAdmission.looksMov(prefix)) return null
        var offset = 0; var sawMovie = false
        // The caller may grow the prefix and ask again. Bound the total
        // rescanned headers across those rounds, not only a single pass.
        repeat(64) {
            if (offset > 1048576 - 16) return null
            if (prefix.size - offset < 8) return PrefixPlan(offset + 8, null)
            val raw = ByteBuffer.wrap(prefix, offset, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xffffffffL
            val type = String(prefix, offset + 4, 4, Charsets.US_ASCII)
            val header = if (raw == 1L) 16 else 8
            if (prefix.size - offset < header) return PrefixPlan(offset + header, null)
            val size = if (raw == 1L) ByteBuffer.wrap(prefix, offset + 8, 8).order(ByteOrder.BIG_ENDIAN).long else raw
            if (size < header) return null
            if (type == "mdat") {
                if (!sawMovie || size > Long.MAX_VALUE - offset) return null
                return PrefixPlan(offset + header, offset.toLong() + size)
            }
            if (type in setOf("moof", "mfra")) return null
            val end = offset.toLong() + size
            if (end > 1048576) return null
            if (type == "moov") { if (sawMovie) return null; sawMovie = true }
            if (prefix.size.toLong() < end) return PrefixPlan(end.toInt(), null)
            offset = end.toInt()
        }
        return null
    }
    override fun requiredPrefixBytes(prefix: ByteArray): Int {
        val planned = plan(prefix) ?: return prefix.size
        if (prefix.size < planned.required || planned.declaredLength == null) return maxOf(prefix.size, planned.required)
        val ledger = (inspectPrefix(prefix) as? IsoBmffAudioAdmission.Result.SurroundQualified)?.ledger ?: return prefix.size
        if (ledger.config.codec !in setOf("eac3", "dts")) return prefix.size
        val first = ledger.packets.first()
        val end = Math.addExact(first.offset, first.size.toLong())
        return if (end <= 1048576) maxOf(prefix.size, end.toInt()) else prefix.size
    }
    private fun inspectPrefix(prefix: ByteArray): IsoBmffAudioAdmission.Result? {
        val planned = plan(prefix) ?: return null
        val length = planned.declaredLength ?: return null
        if (prefix.size < planned.required || length < prefix.size) return null
        val now = { android.os.SystemClock.elapsedRealtime() }
        val deadline = now() + 2000
        val cursor = ContainerHeaderCursor(length, { position, destination, destinationOffset, count ->
            if (position < 0 || position > prefix.size || count.toLong() > prefix.size - position) -1
            else { prefix.copyInto(destination, destinationOffset, position.toInt(), position.toInt() + count); count }
        }, {}, now, deadline)
        return try { IsoBmffAudioAdmission.inspect(cursor) } catch (_: IOException) { null }
    }
    override fun recognizes(prefix: ByteArray): Boolean {
        val result = inspectPrefix(prefix)
        if (result is IsoBmffAudioAdmission.Result.Protected) return true
        val ledger = (result as? IsoBmffAudioAdmission.Result.SurroundQualified)?.ledger ?: return false
        if (!ledger.identityTimeline || ledger.config.codec !in setOf("ac3", "eac3", "dts", "truehd")) return false
        if (ledger.config.codec in setOf("ac3", "truehd")) return true
        val first = ledger.packets.first()
        val end = Math.addExact(first.offset, first.size.toLong())
        if (end > prefix.size) return false
        return inspectSurroundFirstPacket(ledger.config.codec, ledger.config.sampleRate, ledger.config.bytes(),
            prefix.copyOfRange(first.offset.toInt(), end.toInt()), ledger.config.sampleEntry) == SurroundFirstPacketStatus.BOUND_HEADER
    }
    override fun prepare(request: NativeBackendRequest): PreparedNativeAudioInput {
        val proof = IsoBmffAudioPreflight(request.input, { android.os.SystemClock.elapsedRealtime() }, request.cancelled,
            android.os.SystemClock.elapsedRealtime() + 2000)
        val ledger = (proof.inspect() as? IsoBmffAudioAdmission.Result.SurroundQualified)?.ledger
            ?: throw NativeBackendFailure("profile_unqualified", false)
        val source = proof.commitSurround(ledger)
        return SurroundIsoPcmInput(source.receipt.codec, source.receipt.sampleEntry, source.receipt.nominalRate, source.receipt.configuration(),
            source.packets, source.receipt.identityTimeline, source.receipt.trackId, source.receipt.headerDigest())
    }
    override fun prepareHost(request: NativeHostBackendRequest): PreparedNativeAudioInput {
        if (request.input.isCancelled()) throw IOException("Forward movie source cancelled")
        val protection = inspectPrefix(request.prefix())
        if (protection is IsoBmffAudioAdmission.Result.Protected) throw dev.usbdac.player.SourceProtectionException(protection.reason)
        val source = IsoBmffForwardAdmission.inspectSurround(request, { android.os.SystemClock.elapsedRealtime() },
            android.os.SystemClock.elapsedRealtime() + 2000) ?: throw NativeBackendFailure("profile_unqualified", false)
        return SurroundIsoPcmInput(source.receipt.codec, source.receipt.sampleEntry, source.receipt.nominalRate, source.receipt.configuration(),
            source.packets, source.receipt.identityTimeline, source.receipt.trackId, source.receipt.metadataPrefixDigest())
    }
}
