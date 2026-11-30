package dev.usbdac.formats.essential

import dev.usbdac.sourceio.OwnedLocalInputLease
import java.io.Closeable
import java.io.IOException

/** Committed indexed reads borrow the original root; this handle never opens or closes it. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class AacIndexedInput internal constructor(private val owner: OwnedLocalInputLease,
    val ledger: AacLedger, private val validate: () -> Unit, private val verifyHeaders: () -> Unit) : Closeable {
    data class Packet(val codedStart: Long, val codedFrames: Int, val payload: ByteArray)
    private var next = 0
    private var closed = false
    @Synchronized fun seek(codedFrame: Long) {
        check(!closed)
        if (codedFrame < 0 || codedFrame > ledger.codedFrames) throw IOException("AAC seek outside coded interval")
        validate(); verifyHeaders(); validate()
        next = if (codedFrame == ledger.codedFrames) ledger.packets.size else (codedFrame / 1024).toInt()
        if (next < ledger.packets.size && ledger.packets[next].codedStart != next * 1024L) throw IOException("AAC packet ledger changed")
    }
    @Synchronized fun nextPacket(): Packet? {
        check(!closed)
        if (next == ledger.packets.size) return null
        val packet = ledger.packets[next]
        if (packet.headerBytes < 0 || packet.headerBytes >= packet.size || packet.size > 1048576 ||
            packet.codedFrames != 1024 || packet.codedStart != next * 1024L) throw IOException("Invalid AAC packet ledger")
        val offset = Math.addExact(packet.position, packet.headerBytes.toLong())
        val bytes = ByteArray(packet.size - packet.headerBytes)
        var at = 0
        validate()
        while (at < bytes.size) {
            val count = owner.readAt(Math.addExact(offset, at.toLong()), bytes, at, bytes.size - at)
            validate()
            if (count <= 0 || count > bytes.size - at) throw IOException("AAC packet read failed")
            at += count
        }
        next++
        return Packet(packet.codedStart, packet.codedFrames, bytes)
    }
    @Synchronized override fun close() { closed = true }
}
