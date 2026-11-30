package dev.usbdac.formats.essential

/** Conservative admission estimate for the pinned identity/no-edit MOV path only. */
internal object MovAllocationBudget {
    fun allows(samples: Long, mappings: Long, chunks: Long, timings: Long, metadataBytes: Long): Boolean {
        if (samples !in 1..131072 || mappings !in 1..131072 || chunks !in 1..131072 || timings !in 1..131072 || metadataBytes < 0) return false
        return try {
            val estimate = listOf(4L * 1024 * 1024, metadataBytes,
                Math.multiplyExact(samples, 28L + 24 + 14 + 4), Math.multiplyExact(mappings, 28L),
                Math.multiplyExact(chunks, 8L), Math.multiplyExact(timings, 18L), 128L)
                .fold(0L) { total, part -> Math.addExact(total, part) }
            estimate <= 16L * 1024 * 1024 && samples * 24 <= 8L * 1024 * 1024
        } catch (_: ArithmeticException) { false }
    }
}
