package dev.usbdac.validator

import java.io.ByteArrayOutputStream
import java.security.MessageDigest

/** Original, transient FLAC source for MultichannelPcmGoalProbe; no product codec is used. */
internal object MultichannelFlacGoalInput {
    const val WRITER_VERSION = "verbatim-flac-v1"
    const val FORMULA_VERSION = "lane-frame-v1"
    const val SAMPLE_RATE = 48000
    const val BITS_PER_SAMPLE = 32
    const val BLOCK_SIZE = 64
    const val FRAME_COUNT = 147 // Two complete blocks and a 19-sample final block.
    const val MASK_51_BACK = 0x003f
    const val MASK_51_SIDE = 0x060f
    const val MASK_71 = 0x063f
    private const val MASK_FIELD = "WAVEFORMATEXTENSIBLE_CHANNEL_MASK"

    /** Independent source-lane oracle, in ascending WAVE speaker-bit order. */
    fun sample(frame: Int, lane: Int): Int {
        require(frame in 0 until FRAME_COUNT && lane in 0 until 8)
        return when {
            frame == lane -> when (lane) {
                0 -> Int.MIN_VALUE
                1 -> Int.MAX_VALUE
                2 -> 1
                3 -> -1
                4 -> 16777217
                5 -> 16777218
                else -> 0x30000000 + lane
            }
            frame == FRAME_COUNT - 1 - lane -> -0x40000000 + lane * 65537
            else -> (frame * 104729 + lane * 1000003) xor (lane shl 24)
        }
    }

    /** Canonical explicit-mask source for the three supported positive layouts. */
    fun tagged(mask: Int): ByteArray {
        val channels = when (mask) {
            MASK_51_BACK, MASK_51_SIDE -> 6
            MASK_71 -> 8
            else -> throw IllegalArgumentException("unsupported goal mask")
        }
        val value = mask.toString(16).padStart(4, '0')
        return create(channels, listOf("$MASK_FIELD=0x$value".toByteArray(Charsets.UTF_8)))
    }

    /** No mask tag. Empty fields omit the comment block entirely. */
    fun untagged(channels: Int): ByteArray = create(channels, emptyList())

    /** Supplied raw comment fields permit duplicate, malformed and embedded-NUL controls. */
    fun create(channels: Int, commentFields: List<ByteArray>): ByteArray {
        require(channels == 6 || channels == 8)
        require(commentFields.size <= 128 && commentFields.all { it.size <= 4096 })
        require(commentFields.sumOf { it.size.toLong() + 4 } <= 65536)
        val frames = ArrayList<ByteArray>()
        var first = 0
        var number = 0
        while (first < FRAME_COUNT) {
            val count = minOf(BLOCK_SIZE, FRAME_COUNT - first)
            frames.add(frame(channels, number++, first, count))
            first += count
        }
        val md5 = MessageDigest.getInstance("MD5")
        for (index in 0 until FRAME_COUNT) for (lane in 0 until channels) {
            val value = sample(index, lane)
            for (shift in 0..24 step 8) md5.update((value ushr shift).toByte())
        }
        val streamInfo = ByteArrayOutputStream().apply {
            be(BLOCK_SIZE.toLong(), 2); be(BLOCK_SIZE.toLong(), 2)
            be(frames.minOf { it.size }.toLong(), 3); be(frames.maxOf { it.size }.toLong(), 3)
            val properties = (SAMPLE_RATE.toLong() shl 44) or
                ((channels - 1).toLong() shl 41) or (31L shl 36) or FRAME_COUNT.toLong()
            be(properties, 8)
            write(md5.digest())
        }.toByteArray()
        val result = ByteArrayOutputStream()
        result.write(byteArrayOf(0x66, 0x4c, 0x61, 0x43))
        result.metadata(0, commentFields.isEmpty(), streamInfo)
        if (commentFields.isNotEmpty()) {
            val comments = ByteArrayOutputStream().apply {
                val vendor = "MultichannelFlacGoalInput/$WRITER_VERSION".toByteArray(Charsets.UTF_8)
                le(vendor.size); write(vendor); le(commentFields.size)
                commentFields.forEach { le(it.size); write(it) }
            }.toByteArray()
            result.metadata(4, true, comments)
        }
        frames.forEach { result.write(it) }
        return result.toByteArray()
    }

    private fun frame(channels: Int, number: Int, first: Int, count: Int): ByteArray {
        require(number in 0..127 && count in 1..256)
        val header = ByteArrayOutputStream().apply {
            write(0xff); write(0xf8) // Fixed-block strategy.
            write(0x6a) // Explicit 8-bit block size, 48 kHz.
            write(((channels - 1) shl 4) or 0x0e) // Independent channels, 32-bit.
            write(number); write(count - 1)
        }.toByteArray()
        val out = ByteArrayOutputStream()
        out.write(header); out.write(crc(header, 8, 0x07))
        for (lane in 0 until channels) {
            out.write(0x02) // Verbatim subframe, no wasted bits.
            for (index in first until first + count) out.be(sample(index, lane).toLong(), 4)
        }
        val body = out.toByteArray()
        out.be(crc(body, 16, 0x8005).toLong(), 2)
        return out.toByteArray()
    }

    private fun crc(bytes: ByteArray, width: Int, polynomial: Int): Int {
        var value = 0
        val top = 1 shl (width - 1)
        val mask = (1 shl width) - 1
        for (byte in bytes) {
            value = value xor ((byte.toInt() and 0xff) shl (width - 8))
            repeat(8) { value = ((value shl 1) xor if ((value and top) != 0) polynomial else 0) and mask }
        }
        return value
    }

    private fun ByteArrayOutputStream.be(value: Long, bytes: Int) {
        for (shift in (bytes - 1) * 8 downTo 0 step 8) write((value ushr shift).toInt() and 0xff)
    }

    private fun ByteArrayOutputStream.le(value: Int) {
        for (shift in 0..24 step 8) write((value ushr shift) and 0xff)
    }

    private fun ByteArrayOutputStream.metadata(type: Int, last: Boolean, payload: ByteArray) {
        require(payload.size <= 0xffffff)
        write(type or if (last) 0x80 else 0)
        be(payload.size.toLong(), 3)
        write(payload)
    }
}
