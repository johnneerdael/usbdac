package dev.usbdac.formats.essential

import dev.usbdac.sourceio.OwnedLocalInputLease
import java.io.IOException

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal interface AsfPlaybackHost : NativeHostInput {
    fun resetForOpen()
    fun beginReplayBudget()
    fun endReplayBudget()
}

/** Supplies only source-bound header/data extents and prevalidates every fixed ASF packet. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class AsfGuardedHost(private val owner: OwnedLocalInputLease, private val proof: AsfHeaderScan.Evidence,
    private val cancelled: () -> Boolean) : AsfPlaybackHost {
    private val receipt = owner.resourceReceipt()
    private val end = Math.addExact(proof.dataOffset, Math.multiplyExact(proof.packetBytes.toLong(), proof.packetCount))
    private var cursor = 0L; private var cachedIndex = -1L; private var packet: ByteArray? = null
    private var deadline = 0L; private var readBytes = 0L
    override fun beginReplayBudget() { deadline = android.os.SystemClock.elapsedRealtime() + 2000; readBytes = 0 }
    override fun endReplayBudget() { deadline = 0 }
    private fun charge(count: Int) { if (deadline != 0L) { readBytes += count; if (readBytes > 32L * 1024 * 1024) throw IOException("ASF seek byte budget") } }
    override fun resetForOpen() { seek(0) }
    private fun active() {
        if (cancelled() || owner.isCancelled()) throw IOException("ASF source cancelled")
        if (deadline != 0L && android.os.SystemClock.elapsedRealtime() > deadline) throw IOException("ASF seek deadline")
        owner.validateIdentity(); if (owner.resourceReceipt() != receipt) throw SourceChangedException("ASF owner changed")
    }
    override fun read(destination: ByteArray, offset: Int, count: Int): Int {
        active(); if (offset < 0 || count < 0 || offset > destination.size - count) throw IOException("ASF host read bounds")
        if (count == 0) return 0
        if (cursor >= end) return -1
        if (cursor < proof.dataOffset) {
            val allowed = minOf(count.toLong(), proof.dataOffset - cursor).toInt()
            val n = owner.readAt(cursor, destination, offset, allowed); active()
            if (n <= 0 || n > allowed) throw IOException("ASF header read")
            charge(n); cursor += n; return n
        }
        val relative = cursor - proof.dataOffset; val index = relative / proof.packetBytes; val inPacket = (relative % proof.packetBytes).toInt()
        if (index !in 0 until proof.packetCount) throw IOException("ASF packet index")
        if (index != cachedIndex) {
            val bytes = ByteArray(proof.packetBytes); var filled = 0; val start = proof.dataOffset + index * proof.packetBytes
            while (filled < bytes.size) {
                active(); val n = owner.readAt(start + filled, bytes, filled, bytes.size - filled); active()
                if (n <= 0 || n > bytes.size - filled) throw IOException("ASF packet read")
                charge(n); filled += n
            }
            AsfPacketGuard.validate(bytes, proof.streamNumber)
            packet = bytes; cachedIndex = index
        }
        val data = checkNotNull(packet); val n = minOf(count, data.size - inPacket)
        data.copyInto(destination, offset, inPacket, inPacket + n); cursor += n; active(); return n
    }
    override fun position() = cursor
    override fun size() = end
    override fun access() = NativeHostAccess.STABLE_POSITIONAL
    override fun seek(position: Long) { active(); if (position !in 0..end) throw IOException("ASF host seek range"); cursor = position }
    override fun isCancelled() = cancelled() || owner.isCancelled()
}

/** One-pass ASF stream: preflight prefix is replayed, each data packet is validated before demux. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class AsfStreamGuardedHost(private val upstream: NativeHostInput, private val proof: AsfHeaderScan.Evidence,
    prefix: ByteArray, private val cancelled: () -> Boolean) : AsfPlaybackHost {
    private val original = prefix.copyOf(); private var position = 0L; private var opened = false
    private var index = 0L; private var within = 0; private var packet: ByteArray? = null
    private val end = Math.addExact(proof.dataOffset, Math.multiplyExact(proof.packetBytes.toLong(), proof.packetCount))
    init { require(original.size.toLong() == proof.dataOffset && original.size <= 65536) }
    override fun resetForOpen() {
        if (opened) throw IOException("ASF one-pass source cannot rewind")
        val actual = ByteArray(original.size); var read = 0
        while (read < actual.size) {
            if (isCancelled()) throw IOException("ASF source cancelled")
            val n = upstream.read(actual, read, actual.size - read)
            if (n <= 0 || n > actual.size - read) throw IOException("ASF prefix truncated")
            read += n
        }
        if (!actual.contentEquals(original)) throw SourceChangedException("ASF stream prefix changed")
        opened = true; position = 0
    }
    override fun read(destination: ByteArray, offset: Int, count: Int): Int {
        if (!opened || isCancelled()) throw IOException("ASF stream unavailable")
        if (offset < 0 || count < 0 || offset > destination.size - count) throw IOException("ASF stream read bounds")
        if (count == 0) return 0
        if (position >= end) return -1
        if (position < proof.dataOffset) {
            val n = minOf(count.toLong(), proof.dataOffset - position).toInt()
            original.copyInto(destination, offset, position.toInt(), position.toInt() + n); position += n; return n
        }
        if (packet == null) {
            if (index >= proof.packetCount) throw IOException("ASF packet count")
            val next = ByteArray(proof.packetBytes); var at = 0
            while (at < next.size) {
                if (isCancelled()) throw IOException("ASF source cancelled")
                val n = upstream.read(next, at, next.size - at)
                if (n <= 0 || n > next.size - at) throw IOException("ASF packet truncated")
                at += n
            }
            AsfPacketGuard.validate(next, proof.streamNumber); packet = next; within = 0
        }
        val bytes = checkNotNull(packet); val n = minOf(count, bytes.size - within)
        bytes.copyInto(destination, offset, within, within + n); within += n; position += n
        if (within == bytes.size) { packet = null; index++ }
        return n
    }
    override fun position() = position
    override fun size() = if (upstream.size() < 0) -1 else end
    override fun access() = NativeHostAccess.SEQUENTIAL_ONLY
    override fun seek(position: Long): Unit = throw IOException("ASF one-pass source cannot seek")
    override fun isCancelled() = cancelled() || upstream.isCancelled()
    override fun beginReplayBudget(): Unit = throw IOException("ASF one-pass source cannot replay")
    override fun endReplayBudget() = Unit
}
