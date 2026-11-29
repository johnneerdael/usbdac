package dev.usbdac.formats.essential

import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class ReplayHostIoTest {
    private class OneShot(private val bytes: ByteArray) : NativeHostIo {
        var physical = 0; var reads = 0
        override fun read(bytes: ByteArray, offset: Int, count: Int): Int {
            reads++
            if (physical == this.bytes.size) return -1
            val n = minOf(count, this.bytes.size - physical)
            this.bytes.copyInto(bytes, offset, physical, physical + n); physical += n
            return n
        }
        override fun seek(relative: Long) { throw IOException("nonseekable") }
        override fun size() = bytes.size.toLong()
        override fun position() = physical.toLong()
        override fun isSeekable() = false
        override fun isCancelled() = false
    }
    @Test fun candidateReplaysPrefixWithoutReopeningOrLosingData() {
        val upstream = OneShot(byteArrayOf(1, 2, 3, 4, 5)); val replay = ReplayHostIo(upstream, 5)
        val buf = ByteArray(5)
        assertEquals(3, replay.read(buf, 0, 3))
        replay.rewindForCandidate()
        assertEquals(2, replay.read(buf, 0, 2)); assertArrayEquals(byteArrayOf(1, 2), buf.copyOf(2))
        replay.commit()
        assertEquals(1, replay.read(buf, 0, 5)); assertEquals(3, buf[0].toInt())
        assertEquals(2, replay.read(buf, 0, 5)); assertArrayEquals(byteArrayOf(4, 5), buf.copyOf(2))
        assertEquals(5, upstream.physical)
    }
    @Test fun committedSeekableInputDiscardsUnreadReplayAfterSuccessfulSeek() {
        val data = byteArrayOf(1, 2, 3, 4, 5)
        val upstream = object : NativeHostIo {
            var physical = 0
            override fun read(bytes: ByteArray, offset: Int, count: Int): Int {
                if (physical == data.size) return -1
                val n = minOf(count, data.size - physical)
                data.copyInto(bytes, offset, physical, physical + n); physical += n; return n
            }
            override fun seek(relative: Long) { physical = relative.toInt() }
            override fun size() = data.size.toLong()
            override fun position() = physical.toLong()
            override fun isSeekable() = true
            override fun isCancelled() = false
        }
        val replay = ReplayHostIo(upstream, 5); val bytes = ByteArray(5)
        assertEquals(4, replay.read(bytes, 0, 4)); replay.rewindForCandidate()
        assertEquals(1, replay.read(bytes, 0, 1)); replay.commit()
        replay.seek(4)
        assertEquals(1, replay.read(bytes, 0, 5)); assertEquals(5, bytes[0].toInt())
    }
    @Test fun failedReopenPoisonsOldReplayBeforeAnyFurtherRead() {
        val upstream = object : NativeHostIo {
            override fun read(bytes: ByteArray, offset: Int, count: Int): Int { bytes[offset] = 7; return 1 }
            override fun seek(relative: Long) = Unit
            override fun size() = 10L
            override fun position() = 1L
            override fun isSeekable() = true
            override fun isCancelled() = false
        }
        val input = ReplayHostIo(upstream, 5)
        assertEquals(1, input.read(ByteArray(1), 0, 1)); input.rewindForCandidate(); input.commit()
        try { input.seekForStock(2) { throw IOException("Changed ETag") }; fail("expected mismatch") } catch (_: IOException) { }
        try { input.read(ByteArray(1), 0, 1); fail("must not replay old bytes") } catch (_: IOException) { }
    }
    @Test fun precommitStopsAtLimitBeforeReadingMore() {
        val upstream = OneShot(byteArrayOf(1, 2, 3)); val replay = ReplayHostIo(upstream, 2)
        assertEquals(2, replay.read(ByteArray(5), 0, 5))
        try { replay.read(ByteArray(1), 0, 1); fail("expected bounded probe error") } catch (_: IOException) { }
        assertEquals(2, upstream.physical)
    }
}
