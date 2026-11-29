package dev.usbdac.formats.essential

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

/** Bounded structural inspection; sample payload never reaches a decoder during classification. */
internal object ContainerAdmission {
    sealed interface Decision {
        data class Native(val candidate: NativeCandidate) : Decision
        data class Stock(val reason: String) : Decision
        data class Unqualified(val reason: String) : Decision
        data class Protected(val reason: String) : Decision
        data class Corrupt(val reason: String) : Decision
    }
    private val protectedBoxes = setOf("enca", "encv", "sinf", "schm", "tenc", "senc", "pssh", "drms", "drmi", "skcr")
    private val nestedBoxes = setOf("moov", "trak", "mdia", "minf", "stbl", "edts", "dinf", "udta", "wave", "moof", "traf", "mfra")
    fun looksMov(bytes: ByteArray): Boolean = bytes.size >= 12 && ascii(bytes, 4, 4) == "ftyp"
    fun looksCaf(bytes: ByteArray): Boolean = bytes.size >= 8 && ascii(bytes, 0, 4) == "caff"
    fun flac(bytes: ByteArray): Decision {
        if (bytes.size < 4 || ascii(bytes, 0, 4) != "fLaC") return Decision.Stock("Not native FLAC")
        if (bytes.size < 42) return Decision.Corrupt("Truncated FLAC STREAMINFO")
        if (u8(bytes, 4) and 0x7f != 0 || u8(bytes, 5) != 0 || u8(bytes, 6) != 0 || u8(bytes, 7) != 34)
            return Decision.Corrupt("Invalid FLAC STREAMINFO")
        val packed = ByteBuffer.wrap(bytes, 18, 8).order(ByteOrder.BIG_ENDIAN).long
        val rate = (packed ushr 44).toInt(); val channels = ((packed ushr 41) and 7).toInt() + 1
        val bits = ((packed ushr 36) and 31).toInt() + 1
        if (rate !in 1..384000) return Decision.Corrupt("Invalid FLAC sample rate")
        return if (NativeRegistry.accepts(NativeCodec.FLAC, bits, channels)) Decision.Native(NativeCandidate(NativeContainer.FLAC, NativeCodec.FLAC))
        else Decision.Unqualified("FLAC layout or precision not qualified")
    }
    fun inspectMov(bytes: ByteArray): Decision {
        if (!looksMov(bytes)) return Decision.Stock("Not ISO BMFF")
        return try {
            val budget = Budget()
            val top = boxes(bytes, 0, bytes.size, budget)
            var evidence: Decision? = null
            for (box in top) {
                evidence = stronger(evidence, protection(bytes, box))
                if (box.type in setOf("moov", "moof", "mfra")) evidence = stronger(evidence, scanProtection(bytes, box, 0, budget))
                if (box.type in setOf("moof", "mfra", "sidx", "styp")) evidence = stronger(evidence, Decision.Unqualified("Fragmented MP4 unqualified"))
            }
            if (budget.exhausted) evidence = stronger(evidence, Decision.Unqualified("MP4 structure work limit"))
            if (evidence != null) return evidence
            if (top.count { it.type == "moov" } != 1 || top.none { it.type == "mdat" }) return Decision.Corrupt("MP4 missing movie or media data")
            val movie = top.single { it.type == "moov" }
            val tracks = completeBoxes(bytes, movie.payload, movie.end, budget).filter { it.type == "trak" }
            if (tracks.size != 1) return Decision.Unqualified("MP4 requires one audio-only track")
            val mdia = completeBoxes(bytes, tracks.single().payload, tracks.single().end, budget).singleOrNull { it.type == "mdia" }
                ?: return Decision.Corrupt("MP4 track lacks media box")
            val mediaChildren = completeBoxes(bytes, mdia.payload, mdia.end, budget)
            val handler = mediaChildren.singleOrNull { it.type == "hdlr" } ?: return Decision.Corrupt("MP4 track lacks handler")
            if (handler.end - handler.payload < 12 || ascii(bytes, handler.payload + 8, 4) != "soun")
                return Decision.Stock("MP4 track is not audio-only")
            val minf = mediaChildren.singleOrNull { it.type == "minf" } ?: return Decision.Corrupt("MP4 missing media information")
            val stbl = completeBoxes(bytes, minf.payload, minf.end, budget).singleOrNull { it.type == "stbl" } ?: return Decision.Corrupt("MP4 missing sample table")
            val stsd = completeBoxes(bytes, stbl.payload, stbl.end, budget).singleOrNull { it.type == "stsd" } ?: return Decision.Corrupt("MP4 missing sample description")
            if (stsd.end - stsd.payload < 8 || u32(bytes, stsd.payload + 4) != 1L) return Decision.Unqualified("MP4 sample description is not singular")
            val entries = completeBoxes(bytes, stsd.payload + 8, stsd.end, budget)
            if (entries.size != 1 || entries.single().type != "alac") return Decision.Stock("MP4 audio is not clear ALAC")
            Decision.Native(NativeCandidate(NativeContainer.MOV, NativeCodec.ALAC))
        } catch (_: LimitExceeded) { Decision.Unqualified("MP4 structure work limit") }
        catch (_: IllegalArgumentException) { Decision.Corrupt("Malformed MP4 box bounds") }
    }
    fun inspectCaf(bytes: ByteArray): Decision {
        if (!looksCaf(bytes)) return Decision.Stock("Not CAF")
        if (u8(bytes, 4) != 0 || u8(bytes, 5) != 1 || u8(bytes, 6) != 0 || u8(bytes, 7) != 0)
            return Decision.Unqualified("Unsupported CAF version or flags")
        var at = 8; val found = mutableSetOf<String>(); var descriptionSeen = false
        var tentative: Decision? = null; var chunkCount = 0
        var framesPerPacket = 0L; var packets = -1L; var validFrames = -1L; var priming = -1L; var remainder = -1L
        while (at < bytes.size) {
            if (++chunkCount > MAX_BOXES) return tentative ?: Decision.Unqualified("CAF structure work limit")
            if (bytes.size - at < 12) return Decision.Corrupt("Truncated CAF chunk header")
            val kind = ascii(bytes, at, 4)
            val size = ByteBuffer.wrap(bytes, at + 4, 8).order(ByteOrder.BIG_ENDIAN).long
            if (size < 0 || size > bytes.size.toLong() - at - 12) return Decision.Corrupt("Invalid CAF chunk size")
            val end = at + 12 + size.toInt()
            if (!descriptionSeen && kind != "desc") return Decision.Corrupt("CAF description must come first")
            when (kind) {
                "encr", "drms", "sinf" -> return Decision.Protected("CAF protection chunk $kind")
                "uuid" -> tentative = stronger(tentative, Decision.Unqualified("Unknown CAF UUID chunk"))
                !in setOf("desc", "kuki", "pakt", "data", "free", "chan", "info") -> tentative = stronger(tentative, Decision.Unqualified("Unknown CAF chunk: $kind"))
            }
            if (kind in setOf("desc", "kuki", "pakt", "data") && !found.add(kind)) return Decision.Corrupt("Duplicate CAF chunk")
            if (kind == "desc") {
                if (size != 32L) return Decision.Corrupt("Invalid CAF description")
                descriptionSeen = true
                if (ascii(bytes, at + 20, 4) != "alac") return Decision.Stock("CAF is not ALAC")
                framesPerPacket = u32(bytes, at + 12 + 20)
            }
            if (kind == "pakt") {
                if (size < 24) return Decision.Corrupt("Truncated CAF packet table")
                val table = ByteBuffer.wrap(bytes, at + 12, 24).order(ByteOrder.BIG_ENDIAN)
                packets = table.long; validFrames = table.long; priming = table.int.toLong() and 0xffffffffL; remainder = table.int.toLong() and 0xffffffffL
            }
            if (kind == "info") tentative = stronger(tentative, inspectCafInfo(bytes, at + 12, end))
            // mEditCount is a metadata revision counter, not an audio edit list.
            if (kind == "data" && size < 4) tentative = stronger(tentative, Decision.Corrupt("Truncated CAF data header"))
            at = end
        }
        if (!found.containsAll(setOf("desc", "kuki", "pakt", "data"))) tentative = stronger(tentative, Decision.Corrupt("CAF missing required chunk"))
        if (tentative != null) return tentative
        if (packets <= 0 || packets > 4096 || validFrames < 0 || framesPerPacket <= 0 || framesPerPacket > Int.MAX_VALUE || remainder > Int.MAX_VALUE)
            return Decision.Unqualified("CAF packet table has unsupported bounds")
        if (priming != 0L) return Decision.Unqualified("CAF nonzero priming is not yet qualified")
        val total = try { Math.multiplyExact(packets, framesPerPacket) } catch (_: ArithmeticException) { return Decision.Corrupt("CAF packet count overflow") }
        val accounted = try { Math.addExact(validFrames, remainder) } catch (_: ArithmeticException) { return Decision.Corrupt("CAF frame count overflow") }
        if (total != accounted || validFrames == 0L || remainder >= framesPerPacket)
            return Decision.Unqualified("CAF packet table interval is ambiguous")
        return Decision.Native(NativeCandidate(NativeContainer.CAF, NativeCodec.ALAC,
            CafTrim(packets, validFrames, remainder.toInt(), framesPerPacket.toInt())))
    }
    private fun inspectCafInfo(bytes: ByteArray, start: Int, end: Int): Decision? {
        if (end - start < 4) return Decision.Corrupt("Invalid CAF info chunk")
        val entries = u32(bytes, start)
        if (entries > 4096) return Decision.Unqualified("CAF metadata entry limit")
        var at = start + 4
        repeat(entries.toInt()) {
            val keyEnd = (at until end).firstOrNull { bytes[it] == 0.toByte() } ?: return Decision.Corrupt("Unterminated CAF metadata key")
            val key = ascii(bytes, at, keyEnd - at).lowercase(Locale.ROOT)
            at = keyEnd + 1
            val valueEnd = (at until end).firstOrNull { bytes[it] == 0.toByte() } ?: return Decision.Corrupt("Unterminated CAF metadata value")
            at = valueEnd + 1
            if (key == "drm" || key.startsWith("drm-") || key.startsWith("drm_") || key.startsWith("drm:") || key.startsWith("encryption")) return Decision.Protected("CAF protection metadata")
        }
        return if (at == end) null else Decision.Unqualified("Extra CAF metadata bytes")
    }
    /** Inspect a complete raw moov; exactly one previously validated identity edit may be exempted. */
    internal fun inspectRawMovie(movie: ByteArray, identityEditStart: Int? = null, onNode: () -> Unit = {}): Decision {
        return try {
            val budget = Budget(8192, onNode = onNode); val root = completeBoxes(movie, 0, movie.size, budget).single()
            require(root.type == "moov")
            val protection = scanProtection(movie, root, 0, budget, allowedEditStart = identityEditStart)
            if (protection != null) return protection
            val tracks = completeBoxes(movie, root.payload, root.end, budget).filter { it.type == "trak" }
            if (tracks.size != 1) return Decision.Unqualified("MP4 requires one audio-only track")
            val mdia = completeBoxes(movie, tracks.single().payload, tracks.single().end, budget).singleOrNull { it.type == "mdia" }
                ?: return Decision.Corrupt("MP4 track lacks media box")
            val mediaChildren = completeBoxes(movie, mdia.payload, mdia.end, budget)
            val handler = mediaChildren.singleOrNull { it.type == "hdlr" } ?: return Decision.Corrupt("MP4 track lacks handler")
            if (handler.end - handler.payload < 12 || ascii(movie, handler.payload + 8, 4) != "soun") return Decision.Stock("MP4 track is not audio-only")
            val minf = mediaChildren.singleOrNull { it.type == "minf" } ?: return Decision.Corrupt("MP4 missing media information")
            val stbl = completeBoxes(movie, minf.payload, minf.end, budget).singleOrNull { it.type == "stbl" } ?: return Decision.Corrupt("MP4 missing sample table")
            val stsd = completeBoxes(movie, stbl.payload, stbl.end, budget).singleOrNull { it.type == "stsd" } ?: return Decision.Corrupt("MP4 missing sample description")
            if (stsd.end - stsd.payload < 8 || u32(movie, stsd.payload + 4) != 1L) return Decision.Unqualified("MP4 sample description is not singular")
            val entries = completeBoxes(movie, stsd.payload + 8, stsd.end, budget)
            if (entries.size != 1 || entries.single().type != "alac") return Decision.Stock("MP4 audio is not clear ALAC")
            Decision.Native(NativeCandidate(NativeContainer.MOV, NativeCodec.ALAC))
        } catch (_: LimitExceeded) { Decision.Unqualified("MP4 structure work limit") }
        catch (_: IllegalArgumentException) { Decision.Corrupt("Malformed MP4 movie") }
        catch (_: NoSuchElementException) { Decision.Corrupt("Missing MP4 movie") }
    }

    internal fun inspectRawFragment(fragment: ByteArray, onNode: () -> Unit = {}): Decision? = try {
        val budget = Budget(8192, onNode = onNode); val box = completeBoxes(fragment, 0, fragment.size, budget).single()
        scanProtection(fragment, box, 0, budget)
    } catch (_: LimitExceeded) { Decision.Unqualified("MP4 structure work limit") }
      catch (_: IllegalArgumentException) { Decision.Corrupt("Malformed MP4 fragment") }
      catch (_: NoSuchElementException) { Decision.Corrupt("Missing MP4 fragment") }

    private fun scanProtection(bytes: ByteArray, box: Box, depth: Int, budget: Budget, audioEntry: Boolean = false, allowedEditStart: Int? = null): Decision? {
        var result = if (box.type == "edts" && box.start == allowedEditStart) null else protection(bytes, box)
        if (depth > MAX_DEPTH) return stronger(result, Decision.Unqualified("MP4 nesting limit"))
        try {
            var expectedCount: Long? = null
            val start = when {
                box.type in nestedBoxes -> box.payload
                box.type == "meta" -> {
                    if (box.end - box.payload < 4) return stronger(result, Decision.Corrupt("Invalid MP4 metadata box"))
                    box.payload + 4
                }
                box.type == "stsd" -> {
                    if (box.end - box.payload < 8) return stronger(result, Decision.Corrupt("Invalid sample description"))
                    expectedCount = u32(bytes, box.payload + 4)
                    box.payload + 8
                }
                box.type == "alac" && audioEntry -> {
                    // Only the outer audio sample entry contains a versioned audio header.
                    if (box.end - box.payload < 28) return result else {
                        val version = (u8(bytes, box.payload + 8) shl 8) or u8(bytes, box.payload + 9)
                        val header = when (version) { 0 -> 28; 1 -> 44; 2 -> 64; else -> return stronger(result, Decision.Unqualified("Unknown audio sample entry version")) }
                        if (box.end - box.payload < header) return stronger(result, Decision.Corrupt("Truncated audio sample entry"))
                        box.payload + header
                    }
                }
                else -> return result
            }
            var at = start; var count = 0L
            while (at < box.end) {
                if (!budget.consume()) return stronger(result, Decision.Unqualified("MP4 structure work limit"))
                if (box.end - at < 8) return stronger(result, Decision.Corrupt("Malformed MP4 child boxes"))
                val raw = u32(bytes, at); val header = if (raw == 1L) 16 else 8
                if (box.end - at < header) return stronger(result, Decision.Corrupt("Malformed MP4 child boxes"))
                val size = when (raw) { 0L -> (box.end - at).toLong(); 1L -> ByteBuffer.wrap(bytes, at + 8, 8).order(ByteOrder.BIG_ENDIAN).long; else -> raw }
                if (size < header || size > box.end.toLong() - at) return stronger(result, Decision.Corrupt("Malformed MP4 child boxes"))
                val child = Box(ascii(bytes, at + 4, 4), at, header, at + size.toInt())
                result = stronger(result, scanProtection(bytes, child, depth + 1, budget, box.type == "stsd" && child.type == "alac", allowedEditStart))
                count++; at = child.end
            }
            if (expectedCount != null && expectedCount != count) result = stronger(result, Decision.Corrupt("Sample description count mismatch"))
        } catch (_: ContainerHeaderCursor.Limit) { budget.exhausted = true; result = stronger(result, Decision.Unqualified("MP4 structure work limit")) }
        catch (_: LimitExceeded) { result = stronger(result, Decision.Unqualified("MP4 structure work limit")) }
        catch (_: IllegalArgumentException) { result = stronger(result, Decision.Corrupt("Malformed MP4 child boxes")) }
        return result
    }
    private fun stronger(first: Decision?, second: Decision?): Decision? {
        fun rank(value: Decision?): Int = when (value) {
            is Decision.Protected -> 3
            is Decision.Corrupt -> 2
            is Decision.Unqualified -> 1
            else -> 0
        }
        return if (rank(second) > rank(first)) second else first
    }
    private fun protection(bytes: ByteArray, box: Box): Decision? {
        if (box.type in protectedBoxes) return Decision.Protected("MP4 protection box ${box.type}")
        if (box.type == "uuid") return Decision.Unqualified("Unknown MP4 UUID box")
        if (box.type == "edts") return Decision.Unqualified("MP4 edit list is not qualified")
        if (box.type == "saiz" || box.type == "saio") {
            if (box.end - box.payload < 4) return Decision.Corrupt("Truncated MP4 auxiliary information")
            val flags = (u8(bytes, box.payload + 1) shl 16) or (u8(bytes, box.payload + 2) shl 8) or u8(bytes, box.payload + 3)
            if (flags and 1 != 0) {
                if (box.end - box.payload < 12) return Decision.Corrupt("Truncated MP4 auxiliary information type")
                if (ascii(bytes, box.payload + 4, 4) in setOf("cenc", "cens", "cbc1", "cbcs")) return Decision.Protected("Encrypted MP4 auxiliary information")
            }
            return Decision.Unqualified("Unknown MP4 auxiliary information")
        }
        if (box.type == "sgpd" || box.type == "sbgp") {
            if (box.end - box.payload < 8) return Decision.Corrupt("Truncated MP4 sample group")
            return if (ascii(bytes, box.payload + 4, 4) == "seig") Decision.Protected("Encrypted MP4 sample group")
            else Decision.Unqualified("MP4 sample group requires qualification")
        }
        return null
    }
    private data class Box(val type: String, val start: Int, val header: Int, val end: Int) { val payload get() = start + header }
    private class LimitExceeded : RuntimeException()
    private class Budget(var remaining: Int = MAX_BOXES, var exhausted: Boolean = false, val onNode: () -> Unit = {}) {
        fun consume(): Boolean { if (remaining <= 0) { exhausted = true; return false }; onNode(); remaining--; return true }
    }
    private const val MAX_BOXES = 4096
    private const val MAX_DEPTH = 16
    private fun boxes(bytes: ByteArray, start: Int, end: Int, budget: Budget): List<Box> {
        val output = mutableListOf<Box>(); var at = start
        while (at < end) {
            if (!budget.consume()) break
            require(end - at >= 8)
            val raw = u32(bytes, at); val type = ascii(bytes, at + 4, 4)
            val header = if (raw == 1L) 16 else 8
            require(end - at >= header)
            val size = when (raw) { 0L -> (end - at).toLong(); 1L -> ByteBuffer.wrap(bytes, at + 8, 8).order(ByteOrder.BIG_ENDIAN).long; else -> raw }
            require(size >= header && size <= end.toLong() - at)
            val next = at + size.toInt(); output += Box(type, at, header, next); at = next
        }
        return output
    }
    private fun completeBoxes(bytes: ByteArray, start: Int, end: Int, budget: Budget): List<Box> {
        val result = boxes(bytes, start, end, budget)
        if (budget.exhausted) throw LimitExceeded()
        return result
    }
    private fun ascii(bytes: ByteArray, start: Int, length: Int): String = String(bytes, start, length, Charsets.US_ASCII)
    private fun u8(bytes: ByteArray, at: Int): Int = bytes[at].toInt() and 255
    private fun u32(bytes: ByteArray, at: Int): Long = ByteBuffer.wrap(bytes, at, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xffffffffL
}
