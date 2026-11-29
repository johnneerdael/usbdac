package dev.usbdac.player

/** Compact absolute top-level box extents, advanced only from actually observed headers. */
internal class HlsResourceBoxReceipts {
    data class Key(val sourceEpoch: Long, val taskId: Long)
    data class Box(val type: String, val start: Long, val end: Long, val payload: Long, val header: ByteArray)
    private class State(val originalStart: Long) {
        val boxes = ArrayList<Box>()
        var cursor = originalStart
        var openEnded = false
        var quarantined = false
    }
    private val states = LinkedHashMap<Key, State>()
    @Synchronized fun scan(key: Key, originalStart: Long, originalLength: Long, bytes: HlsByteView): List<Box>? {
        val state = states.getOrPut(key) { if (states.size >= 1024) return null else State(originalStart) }
        if (state.quarantined || state.originalStart != originalStart) return null
        fun u32(b: ByteArray, at: Int): Long = ((b[at].toLong() and 255) shl 24) or ((b[at+1].toLong() and 255) shl 16) or
            ((b[at+2].toLong() and 255) shl 8) or (b[at+3].toLong() and 255)
        try {
            for (known in state.boxes) {
                val relative = Math.subtractExact(known.start, originalStart)
                if (relative < 0) return null
                if (!bytes.matchesObserved(relative, known.header)) { state.quarantined = true; return null }
            }
            while (!state.openEnded && state.boxes.size < 8192) {
                val relative = Math.subtractExact(state.cursor, originalStart)
                if (relative < 0) return null
                val first = bytes.read(relative, 8) ?: break
                val type = String(first, 4, 4, Charsets.ISO_8859_1)
                var size = u32(first, 0); var header = 8L; var headerBytes = first
                if (size == 1L) {
                    val extra = bytes.read(Math.addExact(relative, 8L), 8) ?: break
                    if (u32(extra, 0) != 0L) { state.quarantined = true; return null }
                    size = u32(extra, 4); header = 16; headerBytes = first + extra
                }
                if (size == 0L) {
                    if (type != "mdat") { state.quarantined = true; return null }
                    val end = if (originalLength >= 0) Math.addExact(originalStart, originalLength) else Long.MAX_VALUE
                    val payload = Math.addExact(state.cursor, header)
                    if (end < payload) { state.quarantined = true; return null }
                    state.boxes.add(Box(type, state.cursor, end, payload, headerBytes))
                    state.openEnded = true; break
                }
                if (size < header) { state.quarantined = true; return null }
                val end = Math.addExact(state.cursor, size)
                if (originalLength >= 0 && end > Math.addExact(originalStart, originalLength)) { state.quarantined = true; return null }
                // Metadata must be complete before sealing its box; mdat payload need not be present.
                if (type != "mdat" && (size > 2L * 1024 * 1024 || bytes.read(relative, size.toInt()) == null)) break
                state.boxes.add(Box(type, state.cursor, end, Math.addExact(state.cursor, header), headerBytes))
                state.cursor = end
            }
            if (state.boxes.size >= 8192) { state.quarantined = true; return null }
            return state.boxes.toList()
        } catch (_: ArithmeticException) { state.quarantined = true; return null }
    }
    @Synchronized fun discardLoad(epoch: Long, task: Long) { states.remove(Key(epoch, task)) }
    @Synchronized fun clear() = states.clear()
}
