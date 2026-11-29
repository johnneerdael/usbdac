package dev.usbdac.formats.essential

/** Immutable virtual CAF data-size field; raw host reads and structural digests stay unchanged. */
internal class NativeHeaderOverlay private constructor(val receipt: Receipt, private val replacement: ByteArray) {
    val fieldOffset: Long get() = receipt.fieldOffset
    internal class Receipt internal constructor(
        val sourceGeneration: String, val resource: LocalResourceReceipt, val fieldOffset: Long,
        rawSize: ByteArray, replacement: ByteArray, headerDigest: ByteArray, val validBits: Int,
    ) {
        private val raw = rawSize.copyOf()
        private val virtual = replacement.copyOf()
        private val digest = headerDigest.copyOf()
        val reason: String = "caf_final_data_size_from_stable_eof"
        val coverage: String = "caf_desc_cookie_pakt_data_protection_v1"
        val fieldLength: Int = 8
        fun matches(generation: String, current: LocalResourceReceipt, currentDigest: ByteArray): Boolean =
            generation == sourceGeneration && current == resource && java.security.MessageDigest.isEqual(digest, currentDigest)
        fun rawSize(): ByteArray = raw.copyOf()
        fun virtualSize(): ByteArray = virtual.copyOf()
        fun rawHeaderDigest(): ByteArray = digest.copyOf()
    }
    companion object {
        /** Only a structurally admitted final data chunk with an originally unknown size qualifies. */
        fun finalCafData(fieldOffset: Long, logicalLength: Long, rawSize: ByteArray, sourceGeneration: String,
            resource: LocalResourceReceipt, headerDigest: ByteArray, validBits: Int): NativeHeaderOverlay {
            require(fieldOffset >= 4 && rawSize.size == 8 && rawSize.all { it == 0xff.toByte() })
            require(sourceGeneration.isNotEmpty() && resource.token.isNotEmpty() && resource.grantOffset >= 0 &&
                resource.grantLength == logicalLength && headerDigest.size == 32 && validBits in setOf(16, 20, 24, 32))
            val payloadStart = Math.addExact(fieldOffset, 8L)
            require(logicalLength >= payloadStart && logicalLength - payloadStart >= 4)
            val size = logicalLength - payloadStart
            val bytes = ByteArray(8) { i -> (size ushr (56 - i * 8)).toByte() }
            return NativeHeaderOverlay(Receipt(sourceGeneration, resource, fieldOffset, rawSize, bytes, headerDigest, validBits), bytes)
        }
    }

    fun verifyBinding(sourceGeneration: String, resource: LocalResourceReceipt, rawHeaderDigest: ByteArray) {
        if (!receipt.matches(sourceGeneration, resource, rawHeaderDigest)) throw SourceChangedException("CAF overlay receipt is stale")
    }

    /** Apply only to returned native-view bytes; cursor and ownership remain with the caller. */
    fun apply(logicalOffset: Long, buffer: ByteArray, offset: Int, count: Int) {
        require(logicalOffset >= 0 && offset >= 0 && count >= 0 && offset <= buffer.size - count)
        val readEnd = Math.addExact(logicalOffset, count.toLong())
        val fieldEnd = Math.addExact(fieldOffset, 8L)
        val start = maxOf(logicalOffset, fieldOffset)
        val end = minOf(readEnd, fieldEnd)
        if (start < end) replacement.copyInto(buffer, offset + (start - logicalOffset).toInt(),
            (start - fieldOffset).toInt(), (end - fieldOffset).toInt())
    }
}
