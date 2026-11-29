package dev.usbdac.formats.gme

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.usbdac.sourceio.LocalResourceReceipt
import dev.usbdac.sourceio.OwnedLocalInputLease
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class GmeMemoryGoalProbe {
    private class Memory(private val bytes: ByteArray) : OwnedLocalInputLease {
        private var stopped = false
        var closed = false
        override fun readAt(relative: Long, buffer: ByteArray, offset: Int, count: Int): Int {
            if (stopped || closed) return -1
            val n = minOf(count, bytes.size - relative.toInt(), 1021)
            if (n <= 0) return -1
            bytes.copyInto(buffer, offset, relative.toInt(), relative.toInt() + n)
            return n
        }
        override fun grantedLength(): Long = bytes.size.toLong()
        override fun validateIdentity() { check(!closed) }
        override fun resourceReceipt() = LocalResourceReceipt("authored-memory",0,bytes.size.toLong(),"immutable")
        override fun cancel() { stopped = true }
        override fun isCancelled() = stopped
        override fun close() { closed = true }
    }
    private fun source(): ByteArray {
        val commands = byteArrayOf(0x4f,0xf0.toByte(),0x50,0x84.toByte(),0x50,0x10,0x50,0x90.toByte(),
            0x61,0x44,0xac.toByte(),0x61,0x44,0xac.toByte(),0x61,0x44,0xac.toByte(),0x66)
        val bytes = ByteArray(64 + commands.size)
        "Vgm ".toByteArray().copyInto(bytes)
        fun put32(at: Int, value: Int) { repeat(4) { bytes[at + it] = (value ushr (it * 8)).toByte() } }
        put32(4,bytes.size-4); put32(8,0x150); put32(12,3579545); put32(0x18,132300); put32(0x34,12)
        commands.copyInto(bytes,64)
        return bytes
    }
    private fun compressed(bytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(); GZIPOutputStream(out).use { it.write(bytes) }; return out.toByteArray()
    }
    private fun waitLedger(bytes: ByteArray): Long {
        var at = 64; var waits = 0L
        while (at < bytes.size) when (bytes[at++].toInt() and 255) {
            0x4f, 0x50 -> at++
            0x61 -> { waits += (bytes[at].toInt() and 255) or ((bytes[at + 1].toInt() and 255) shl 8); at += 2 }
            0x62 -> waits += 735
            0x63 -> waits += 882
            0x66 -> return waits
            else -> error("unexpected authored command")
        }
        error("missing VGM end")
    }
    private fun render(source: ByteArray, chunk: Int): Pair<GmeInfo, ShortArray> {
        val memory = Memory(source)
        val session = GmeSession.prepare(memory,GmePlan(96000))
        try {
            session.select(0,1)
            val all = ShortArray(192000); var offset = 0
            while (true) {
                val block = session.render(chunk) ?: break
                assertTrue(block.size % 2 == 0 && block.size <= chunk * 2)
                block.copyInto(all,offset); offset += block.size; session.consume(block.size / 2)
            }
            assertEquals(all.size,offset)
            val info = session.info(); assertEquals(96000L,info.frameCursor); assertFalse(info.engineEndedEarly)
            session.seek(12345,2); val after = requireNotNull(session.render(63))
            assertArrayEquals(all.copyOfRange(12345*2,(12345+63)*2),after)
            session.consume(0); assertArrayEquals(after,session.render(63))
            session.seek(96000,3); assertNull(session.render(63))
            session.seek(0,4); assertArrayEquals(all.copyOfRange(0,514),session.render(257))
            assertTrue(runCatching { session.select(1,5) }.isFailure)
            session.cancel(); assertTrue(runCatching { session.render(63) }.isFailure)
            return info to all
        } finally { session.close(); assertTrue(memory.closed) }
    }
    @Test fun authoredVgmAndVgzHaveOnePolicyIntervalAndReplay() {
        val start = android.os.SystemClock.elapsedRealtimeNanos()
        val raw = source(); assertEquals(132300L,waitLedger(raw)); assertTrue(waitLedger(raw) > 2 * 44100)
        val wrong = raw.copyOf().also { it[73] = (it[73] + 1).toByte() }; assertNotEquals(132300L,waitLedger(wrong))
        val (plain, pcm) = render(raw,4096); val (gzip, other) = render(compressed(raw),257)
        assertEquals(plain.innerSha256,gzip.innerSha256); assertNotEquals(plain.sourceSha256,gzip.sourceSha256)
        assertArrayEquals(pcm,other); assertTrue(pcm.any { it.toInt() != 0 })
        val energy = LongArray(2)
        for (frame in 4096 until 48000) for (channel in 0..1) energy[channel] += kotlin.math.abs(pcm[frame * 2 + channel].toInt()).toLong()
        val dominant = if (energy[0] >= energy[1]) 0 else 1
        assertTrue(energy[dominant] > 2 * energy[1 - dominant])
        var previous = 0; var crossings = 0
        for (frame in 4096 until 48000) {
            val sample = pcm[frame * 2 + dominant].toInt()
            if ((sample < 0 && previous >= 0) || (sample >= 0 && previous < 0)) crossings++
            previous = sample
        }
        assertTrue("430 Hz PSG window: $crossings crossings", crossings in 651..949)
        assertTrue(runCatching { render(raw.copyOf(raw.size-1),63) }.isFailure)
        val corrupt = compressed(raw).also { it[it.size-8] = (it[it.size-8].toInt() xor 1).toByte() }
        val corruptOwner = Memory(corrupt)
        assertTrue(runCatching { GmeSession.prepare(corruptOwner,GmePlan(96000)) }.isFailure)
        assertTrue(corruptOwner.closed)
        val memory = android.os.Debug.MemoryInfo().also { android.os.Debug.getMemoryInfo(it) }
        android.util.Log.i("GmeMemoryGoalProbe", "frames=96000 source_waits=132300 elapsed_ns=${android.os.SystemClock.elapsedRealtimeNanos()-start} native_bytes=${android.os.Debug.getNativeHeapAllocatedSize()} pss_kb=${memory.totalPss}")
    }
}
