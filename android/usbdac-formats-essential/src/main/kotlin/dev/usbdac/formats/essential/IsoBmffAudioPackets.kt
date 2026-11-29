package dev.usbdac.formats.essential

import dev.usbdac.sourceio.OwnedLocalInputLease
import java.io.IOException

/** Immutable sample-table location and timing in the source media timescale. Trim values are decoded PCM frames. */
internal data class IsoBmffAudioPacketLocation(
    val offset: Long, val size: Int, val pts: Long, val dts: Long, val duration: Long,
    val configurationRevision: Long, val leadingTrim: Long = 0, val trailingTrim: Long = 0,
    val decoderPreroll: Boolean = false,
) {
    init {
        require(offset >= 0 && size in 1..8 * 1024 * 1024 && duration > 0 && configurationRevision >= 0 && leadingTrim >= 0 && trailingTrim >= 0)
    }
}

/** Adapts an admitted clear USAC packet ledger with one immutable sample-description ASC. */
internal class IsoBmffUsacAccessUnitSource(private val source: IsoBmffPacketReader) : UsacAccessUnitSource {
    private var next = 0
    @Volatile private var cancelled = false
    override val audioSpecificConfig: ByteArray get() = source.codecConfig()
    override fun nextAccessUnit(): UsacAccessUnit? {
        if (cancelled) throw IOException("USAC movie source cancelled")
        if (next == source.packetCount) return null
        val packet = source.read(next)
        val location = packet.location
        if (source.timescale > Int.MAX_VALUE) throw IOException("USAC movie timescale")
        if (location.configurationRevision != 0L) throw IOException("USAC sample-description revision unsupported")
        val result = UsacAccessUnit(packet.bytes(), location.pts, location.dts, location.duration, source.timescale.toInt(),
            location.configurationRevision, location.decoderPreroll, location.leadingTrim, location.trailingTrim)
        next++
        return result
    }
    override fun rewind() { if (cancelled) throw IOException("USAC movie source cancelled"); source.verifyForSeek(); next = 0 }
    override fun cancel() { cancelled = true }
    override fun close() { cancelled = true }
}

internal class IsoBmffAudioPacket(val location: IsoBmffAudioPacketLocation, bytes: ByteArray) {
    private val payload = bytes.copyOf()
    fun bytes(): ByteArray = payload.copyOf()
}

internal interface IsoBmffPacketReader {
    val timescale: Long
    val packetCount: Int
    fun codecConfig(): ByteArray
    fun location(index: Int): IsoBmffAudioPacketLocation
    val seekable: Boolean
    fun verifyForSeek()
    fun read(index: Int): IsoBmffAudioPacket
}

/** Reads immutable packet copies only from the already granted owner. */
internal class IsoBmffAudioPacketSource(
    private val owner: OwnedLocalInputLease,
    override val timescale: Long,
    codecConfig: ByteArray,
    locations: List<IsoBmffAudioPacketLocation>,
    private val active: () -> Unit,
    private val verifyHeaders: () -> Unit,
) : IsoBmffPacketReader {
    private val config = codecConfig.copyOf()
    private val packets = locations.toList()
    init { require(timescale > 0 && config.size <= 1048576 && packets.isNotEmpty() && packets.size <= 131072) }
    override fun codecConfig(): ByteArray = config.copyOf()
    override val packetCount: Int get() = packets.size
    override val seekable: Boolean get() = true
    override fun location(index: Int): IsoBmffAudioPacketLocation = packets.getOrNull(index) ?: throw IOException("Movie packet index")
    override fun verifyForSeek() { active(); verifyHeaders(); active() }
    override fun read(index: Int): IsoBmffAudioPacket {
        val location = packets.getOrNull(index) ?: throw IOException("Movie packet index")
        val payload = ByteArray(location.size); var offset = 0
        while (offset < payload.size) {
            active()
            val count = owner.readAt(Math.addExact(location.offset, offset.toLong()), payload, offset, payload.size - offset)
            active()
            if (count <= 0 || count > payload.size - offset) throw IOException("Movie packet truncated")
            offset += count
        }
        return IsoBmffAudioPacket(location, payload)
    }
}

/** Sequential committed-host reader. It never reopens or seeks its source. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class ForwardIsoBmffPacketSource(
    private val host: NativeHostInput,
    override val timescale: Long,
    codecConfig: ByteArray,
    locations: List<IsoBmffAudioPacketLocation>,
    checkedPrefix: ByteArray,
) : IsoBmffPacketReader {
    private val config = codecConfig.copyOf()
    private val packets = locations.toList()
    private val prefix = checkedPrefix.copyOf()
    private var next = 0
    private var prefixVerified = false
    init {
        require(timescale > 0 && config.size <= 1048576 && prefix.isNotEmpty() && prefix.size <= 1048576 &&
            packets.isNotEmpty() && packets.size <= 131072)
        var last = prefix.size.toLong()
        for (packet in packets) {
            require(packet.offset >= last && packet.offset - last <= 1048576)
            last = Math.addExact(packet.offset, packet.size.toLong())
        }
    }
    override val packetCount: Int get() = packets.size
    override val seekable: Boolean get() = false
    override fun location(index: Int): IsoBmffAudioPacketLocation = packets.getOrNull(index) ?: throw IOException("Movie packet index")
    override fun codecConfig(): ByteArray = config.copyOf()
    override fun verifyForSeek(): Nothing = throw IOException("Sequential movie source cannot rewind")
    private fun readFully(bytes: ByteArray) {
        var offset = 0
        while (offset < bytes.size) {
            if (host.isCancelled()) throw IOException("Movie source cancelled")
            val count = host.read(bytes, offset, bytes.size - offset)
            if (host.isCancelled()) throw IOException("Movie source cancelled")
            if (count <= 0 || count > bytes.size - offset) throw IOException("Movie source truncated")
            offset += count
        }
    }
    override fun read(index: Int): IsoBmffAudioPacket {
        if (index != next) throw IOException("Sequential movie packet order")
        if (!prefixVerified) {
            if (host.position() != 0L) throw IOException("Sequential movie source position")
            val actual = ByteArray(prefix.size); readFully(actual)
            if (!actual.contentEquals(prefix)) throw SourceChangedException("Movie metadata prefix changed")
            prefixVerified = true
        }
        val packet = packets.getOrNull(index) ?: throw IOException("Movie packet index")
        var skip = packet.offset - host.position()
        if (skip !in 0L..1048576L) throw IOException("Sequential movie packet offset")
        val scratch = ByteArray(8192)
        while (skip > 0) {
            if (host.isCancelled()) throw IOException("Movie source cancelled")
            val requested = minOf(skip, scratch.size.toLong()).toInt()
            val count = host.read(scratch, 0, requested)
            if (host.isCancelled()) throw IOException("Movie source cancelled")
            if (count <= 0 || count > requested) throw IOException("Movie source truncated")
            skip -= count
        }
        val bytes = ByteArray(packet.size); readFully(bytes)
        if (host.isCancelled()) throw IOException("Movie source cancelled")
        next++
        return IsoBmffAudioPacket(packet, bytes)
    }
}
