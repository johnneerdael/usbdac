package dev.usbdac.formats.essential

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Bounded ALAC movie-table proof; media samples are never read during this scan. */
internal object MovHeaderScan {
    data class Result(val decision: ContainerAdmission.Decision, val media: List<LongRange> = emptyList(),
        val packetPositions: LongArray? = null, val packetTimestamps: LongArray? = null, val packetSizes: IntArray? = null,
        val format: HeaderFormatEvidence? = null)
    private class Malformed(message: String) : IOException(message)
    private data class Box(val type: String, val start: Int, val payload: Int, val end: Int)

    fun inspect(cursor: ContainerHeaderCursor): Result {
        var protectedFound = false
        fun u32(b: ByteArray, p: Int): Long = ByteBuffer.wrap(b, p, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xffffffffL
        fun i32(b: ByteArray, p: Int): Int = ByteBuffer.wrap(b, p, 4).order(ByteOrder.BIG_ENDIAN).int
        fun boxes(b: ByteArray, start: Int, end: Int, depth: Int): List<Box> {
            val result = mutableListOf<Box>(); var p = start
            while (p < end) {
                cursor.node(depth)
                if (end - p < 8) throw Malformed("Truncated movie box")
                val raw = u32(b, p); val hdr = if (raw == 1L) 16 else 8
                if (end - p < hdr) throw Malformed("Truncated movie box header")
                val size = when (raw) { 0L -> (end - p).toLong(); 1L -> ByteBuffer.wrap(b, p + 8, 8).order(ByteOrder.BIG_ENDIAN).long; else -> raw }
                if (size < hdr || size > (end - p).toLong()) throw Malformed("Invalid movie box bounds")
                val next = p + size.toInt(); result += Box(String(b, p + 4, 4, Charsets.US_ASCII), p, p + hdr, next); p = next
            }
            return result
        }
        fun one(list: List<Box>, type: String): Box {
            val matches = list.filter { it.type == type }
            if (matches.size != 1) throw Malformed("Missing or duplicate $type")
            return matches.single()
        }
        try {
            var pos = 0L; var ftyp: ByteArray? = null; var movie: ByteArray? = null
            val media = mutableListOf<LongRange>()
            var ambiguous = false
            while (pos < cursor.length) {
                cursor.node(0)
                val h = cursor.read(pos, 8); val raw = u32(h, 0); val kind = String(h, 4, 4, Charsets.US_ASCII)
                val header = if (raw == 1L) 16 else 8
                val size = when (raw) { 0L -> cursor.length - pos; 1L -> ByteBuffer.wrap(cursor.read(pos + 8, 8)).order(ByteOrder.BIG_ENDIAN).long; else -> raw }
                if (size < header || size > cursor.length - pos) throw Malformed("Invalid top-level movie bounds")
                val end = pos + size
                when (kind) {
                    "mdat" -> { if (size <= header) throw Malformed("Empty media data"); media += (pos + header)..(end - 1) }
                    "ftyp", "moov", "moof", "mfra" -> {
                        if (size > 4L * 1024 * 1024 || size > Int.MAX_VALUE) throw ContainerHeaderCursor.Limit("Movie metadata limit")
                        val data = cursor.read(pos, size.toInt())
                        when (kind) {
                            "ftyp" -> { if (ftyp != null) throw Malformed("Duplicate ftyp"); ftyp = data }
                            "moov" -> {
                                if (movie != null) throw Malformed("Duplicate moov")
                                if (ContainerAdmission.inspectRawMovie(data, onNode = { cursor.node(0) }) is ContainerAdmission.Decision.Protected) protectedFound = true
                                movie = data
                            }
                            else -> { if (ContainerAdmission.inspectRawFragment(data) { cursor.node(0) } is ContainerAdmission.Decision.Protected) protectedFound = true; ambiguous = true }
                        }
                    }
                    "pssh", "senc", "sinf", "tenc" -> protectedFound = true
                    "free", "skip", "wide" -> Unit
                    else -> ambiguous = true
                }
                pos = end
            }
            if (protectedFound) return Result(ContainerAdmission.Decision.Protected("MP4 protection box"))
            if (ftyp == null) throw Malformed("Missing ftyp"); val moov = movie ?: throw Malformed("Missing moov")
            if (media.isEmpty()) throw Malformed("Missing media data")
            val initial = ContainerAdmission.inspectRawMovie(moov, onNode = { cursor.node(0) })
            if (initial is ContainerAdmission.Decision.Protected || initial is ContainerAdmission.Decision.Corrupt) return Result(initial)
            if (ambiguous) return Result(ContainerAdmission.Decision.Unqualified("Unknown or fragmented movie structure"))
            val root = boxes(moov, 0, moov.size, 0).singleOrNull() ?: throw Malformed("Invalid movie root")
            val children = boxes(moov, root.payload, root.end, 1)
            if (children.any { it.type !in setOf("mvhd", "trak", "udta", "free") } || children.count { it.type == "udta" } > 1)
                return Result(ContainerAdmission.Decision.Unqualified("Unsupported movie metadata structure"))
            children.singleOrNull { it.type == "udta" }?.let { udta ->
                val metadata = boxes(moov, udta.payload, udta.end, 2)
                if (metadata.size != 1 || metadata.single().type != "meta") return Result(ContainerAdmission.Decision.Unqualified("Unsupported movie user metadata"))
                val meta = metadata.single()
                if (meta.end - meta.payload < 4 || i32(moov, meta.payload) != 0) throw Malformed("Invalid movie metadata header")
                val fields = boxes(moov, meta.payload + 4, meta.end, 3)
                if (fields.size != 2) return Result(ContainerAdmission.Decision.Unqualified("Unsupported movie metadata fields"))
                val handler = one(fields, "hdlr"); val list = one(fields, "ilst")
                if (handler.end - handler.payload !in 25..26 || i32(moov, handler.payload) != 0 ||
                    String(moov, handler.payload + 8, 4, Charsets.US_ASCII) != "mdir" || String(moov, handler.payload + 12, 4, Charsets.US_ASCII) != "appl")
                    return Result(ContainerAdmission.Decision.Unqualified("Unsupported movie metadata handler"))
                val items = boxes(moov, list.payload, list.end, 4)
                if (items.size > 64) throw ContainerHeaderCursor.Limit("Movie metadata item limit")
                var totalText = 0L
                for (item in items) {
                    if (!allowedTextTag(u32(moov, item.start + 4))) return Result(ContainerAdmission.Decision.Unqualified("Unsupported movie metadata item"))
                    val values = boxes(moov, item.payload, item.end, 5)
                    if (values.size != 1 || values.single().type != "data") return Result(ContainerAdmission.Decision.Unqualified("Unsupported movie metadata value"))
                    val value = values.single(); val textLength = value.end - value.payload - 8
                    if (textLength !in 0..1024 || i32(moov, value.payload) != 1 || i32(moov, value.payload + 4) != 0)
                        return Result(ContainerAdmission.Decision.Unqualified("Unsupported movie metadata text"))
                    totalText += textLength; if (totalText > 16384) throw ContainerHeaderCursor.Limit("Movie metadata text limit")
                    cursor.consumeWork(textLength.toLong())
                    try { Charsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                        .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(moov, value.payload + 8, textLength)) }
                    catch (_: java.nio.charset.CharacterCodingException) { throw Malformed("Invalid movie metadata text") }
                }
            }
            val mvhd = one(children, "mvhd"); val track = one(children, "trak")
            val trackChildren = boxes(moov, track.payload, track.end, 2)
            if (trackChildren.any { it.type !in setOf("tkhd", "edts", "mdia", "free") }) return Result(ContainerAdmission.Decision.Unqualified("Unsupported movie track metadata"))
            val tkhd = one(trackChildren, "tkhd")
            val mdia = one(trackChildren, "mdia"); val mediaChildren = boxes(moov, mdia.payload, mdia.end, 3)
            if (mediaChildren.any { it.type !in setOf("mdhd", "hdlr", "minf", "free") }) return Result(ContainerAdmission.Decision.Unqualified("Unsupported movie media metadata"))
            val mdhd = one(mediaChildren, "mdhd")
            fun duration(box: Box): Pair<Long, Long> {
                if (box.end - box.payload < 20 || i32(moov, box.payload) != 0) throw ContainerHeaderCursor.Limit("Movie header version not qualified")
                return u32(moov, box.payload + 12) to u32(moov, box.payload + 16)
            }
            val (movieScale, movieDuration) = duration(mvhd); val (mediaScale, mediaDuration) = duration(mdhd)
            if (tkhd.end - tkhd.payload < 24 || (u32(moov, tkhd.payload) ushr 24) != 0L) return Result(ContainerAdmission.Decision.Unqualified("Movie track header version"))
            if (movieScale == 0L || movieScale != mediaScale || movieDuration != mediaDuration || u32(moov, tkhd.payload + 20) != movieDuration)
                return Result(ContainerAdmission.Decision.Unqualified("Movie timeline requires nonidentity mapping"))
            val edit = trackChildren.filter { it.type == "edts" }
            if (edit.size > 1) throw Malformed("Duplicate edit list")
            edit.singleOrNull()?.let {
                val edits = boxes(moov, it.payload, it.end, 3)
                if (edits.size != 1) return Result(ContainerAdmission.Decision.Unqualified("Unsupported movie edit metadata"))
                val elst = one(edits, "elst")
                if (elst.end - elst.payload != 20 || i32(moov, elst.payload) != 0 || u32(moov, elst.payload + 4) != 1L ||
                    u32(moov, elst.payload + 8) != mediaDuration || i32(moov, elst.payload + 12) != 0 || i32(moov, elst.payload + 16) != 0x00010000)
                    return Result(ContainerAdmission.Decision.Unqualified("Nonidentity movie edit"))
            }
            val classified = ContainerAdmission.inspectRawMovie(moov, edit.singleOrNull()?.start) { cursor.node(0) }
            if (classified !is ContainerAdmission.Decision.Native) return Result(classified)
            val minf = one(mediaChildren, "minf"); val minfChildren = boxes(moov, minf.payload, minf.end, 4)
            if (minfChildren.any { it.type !in setOf("smhd", "dinf", "stbl", "free") }) return Result(ContainerAdmission.Decision.Unqualified("Unsupported movie media information"))
            val dinf = one(minfChildren, "dinf"); val dataInfo = boxes(moov, dinf.payload, dinf.end, 5)
            if (dataInfo.size != 1) return Result(ContainerAdmission.Decision.Unqualified("Unsupported movie data information"))
            val dref = one(dataInfo, "dref")
            if (dref.end - dref.payload < 8 || i32(moov, dref.payload) != 0 || u32(moov, dref.payload + 4) != 1L)
                return Result(ContainerAdmission.Decision.Unqualified("Movie data references not singular"))
            val reference = boxes(moov, dref.payload + 8, dref.end, 6).singleOrNull()
                ?: return Result(ContainerAdmission.Decision.Unqualified("Movie data reference not singular"))
            if (reference.type != "url " || reference.end - reference.payload != 4 || i32(moov, reference.payload) != 1)
                return Result(ContainerAdmission.Decision.Unqualified("External movie data reference"))
            val stbl = one(minfChildren, "stbl"); val tables = boxes(moov, stbl.payload, stbl.end, 5)
            if (tables.any { it.type !in setOf("stsd", "stts", "stsc", "stsz", "stco", "co64") })
                return Result(ContainerAdmission.Decision.Unqualified("Movie optional timing or sample table"))
            val stsd = one(tables, "stsd")
            if (stsd.end - stsd.payload < 8 || i32(moov, stsd.payload) != 0 || u32(moov, stsd.payload + 4) != 1L)
                return Result(ContainerAdmission.Decision.Unqualified("Movie sample description not singular"))
            val entry = boxes(moov, stsd.payload + 8, stsd.end, 6).singleOrNull() ?: throw Malformed("Invalid audio sample entry")
            if (entry.type != "alac" || entry.end - entry.payload < 28) return Result(ContainerAdmission.Decision.Unqualified("Movie sample entry not qualified"))
            val bb = ByteBuffer.wrap(moov).order(ByteOrder.BIG_ENDIAN)
            if (bb.getShort(entry.payload + 6).toInt() != 1 || bb.getShort(entry.payload + 8).toInt() != 0)
                return Result(ContainerAdmission.Decision.Unqualified("Movie audio reference or entry version"))
            val entryChildren = boxes(moov, entry.payload + 28, entry.end, 7)
            if (entryChildren.size != 1) return Result(ContainerAdmission.Decision.Unqualified("Unsupported movie audio entry metadata"))
            val cookie = one(entryChildren, "alac")
            if (cookie.end - cookie.start != 36 || i32(moov, cookie.payload) != 0 || moov[cookie.payload + 8] != 0.toByte())
                throw Malformed("Invalid movie ALAC cookie")
            val frames = u32(moov, cookie.payload + 4); val bits = moov[cookie.payload + 9].toInt() and 255
            val channels = moov[cookie.payload + 13].toInt() and 255; val rate = u32(moov, cookie.payload + 24)
            if (frames == 0L || rate != mediaScale || channels != bb.getShort(entry.payload + 16).toInt() ||
                !NativeRegistry.accepts(NativeCodec.ALAC, bits, channels) || frames > 1048576L / channels)
                return Result(ContainerAdmission.Decision.Unqualified("Movie ALAC cookie not qualified"))
            fun table(type: String, entrySize: Int): Pair<Box, Int> {
                val box = one(tables, type)
                if (box.end - box.payload < 8 || i32(moov, box.payload) != 0) throw Malformed("Invalid $type header")
                val count = u32(moov, box.payload + 4)
                if (count > 131072) throw ContainerHeaderCursor.Limit("Movie table count limit")
                if (count * entrySize > (box.end - box.payload - 8).toLong()) throw Malformed("Truncated $type table")
                return box to count.toInt()
            }
            val stsz = one(tables, "stsz")
            if (stsz.end - stsz.payload < 12 || i32(moov, stsz.payload) != 0) throw Malformed("Invalid stsz")
            val defaultSize = u32(moov, stsz.payload + 4); val sampleCount = u32(moov, stsz.payload + 8)
            if (sampleCount !in 1..131072) throw ContainerHeaderCursor.Limit("Movie sample count limit")
            if (defaultSize == 0L && sampleCount * 4 > (stsz.end - stsz.payload - 12).toLong()) throw Malformed("Truncated sample sizes")
            val sizes = LongArray(sampleCount.toInt()) { i -> if (defaultSize != 0L) defaultSize else u32(moov, stsz.payload + 12 + i * 4) }
            if (sizes.any { it <= 0 || it > 8L * 1024 * 1024 }) return Result(ContainerAdmission.Decision.Unqualified("Movie packet size bound"))
            val (stts, timeCount) = table("stts", 8); var timedSamples = 0L; var durationSum = 0L
            val timestamps = LongArray(sampleCount.toInt()); var timeIndex = 0
            repeat(timeCount) { i ->
                cursor.consumeWork(1); val p = stts.payload + 8 + i * 8; val count = u32(moov, p); val delta = u32(moov, p + 4)
                if (count == 0L || delta == 0L) throw Malformed("Invalid sample timing")
                timedSamples = Math.addExact(timedSamples, count); durationSum = Math.addExact(durationSum, Math.multiplyExact(count, delta))
                if (timedSamples > sampleCount) throw Malformed("Excess sample timing entries")
                var stamp = durationSum - count * delta
                repeat(count.toInt()) { cursor.consumeWork(1); timestamps[timeIndex++] = stamp; stamp += delta }
            }
            if (timedSamples != sampleCount || durationSum != mediaDuration) return Result(ContainerAdmission.Decision.Unqualified("Movie sample timeline mismatch"))
            val (stsc, mapCount) = table("stsc", 12)
            if (mapCount == 0) throw Malformed("Empty chunk map")
            val firstChunks = LongArray(mapCount); val samplesPerChunk = LongArray(mapCount)
            repeat(mapCount) { i ->
                val p = stsc.payload + 8 + i * 12; firstChunks[i] = u32(moov, p); samplesPerChunk[i] = u32(moov, p + 4)
                if (firstChunks[i] == 0L || samplesPerChunk[i] == 0L || u32(moov, p + 8) != 1L || (i > 0 && firstChunks[i] <= firstChunks[i-1])) throw Malformed("Invalid chunk map")
            }
            if (firstChunks[0] != 1L) throw Malformed("Chunk map does not start at one")
            val offsetKinds = tables.filter { it.type == "stco" || it.type == "co64" }
            if (offsetKinds.size != 1) return Result(ContainerAdmission.Decision.Unqualified("Movie chunk offset table"))
            val type = offsetKinds.single().type; val width = if (type == "stco") 4 else 8
            val (offsetBox, chunks) = table(type, width); var sample = 0; var mapping = 0; var previousEnd = -1L
            // Positional MOV disables advanced_editlist, so pinned mov_build_index
            // allocates N*24 once, plus a 12-byte-per-sample expanded timing table.
            // Include scanner arrays, raw metadata, source tables and transient
            // stts growth. The 4 MiB reserve covers bounded parser/JNI buffers,
            // box/evidence objects and the qualified text/cookie lane; it is not
            // a whole-process or garbage-collector peak-memory guarantee.
            if (!MovAllocationBudget.allows(sampleCount, mapCount.toLong(), chunks.toLong(), timeCount.toLong(), moov.size.toLong() + ftyp!!.size))
                throw ContainerHeaderCursor.Limit("Movie index or aggregate allocation bound")
            val positions = LongArray(sampleCount.toInt()); var mediaIndex = 0
            if (chunks == 0 || firstChunks.last() > chunks) throw Malformed("Chunk count mismatch")
            repeat(chunks) { i ->
                cursor.consumeWork(1); val chunk = i.toLong() + 1
                while (mapping + 1 < mapCount && firstChunks[mapping + 1] <= chunk) mapping++
                val p = offsetBox.payload + 8 + i * width
                var offset = if (width == 4) u32(moov, p) else bb.getLong(p)
                if (offset < 0 || offset < previousEnd) throw Malformed("Overlapping or reordered chunks")
                val n = samplesPerChunk[mapping]
                if (n > sampleCount - sample) throw Malformed("Too many samples in chunks")
                repeat(n.toInt()) {
                    cursor.consumeWork(1); positions[sample] = offset; val end = Math.addExact(offset, sizes[sample++])
                    while (mediaIndex < media.size && offset > media[mediaIndex].last) { cursor.consumeWork(1); mediaIndex++ }
                    if (mediaIndex == media.size || offset < media[mediaIndex].first || end - 1 > media[mediaIndex].last)
                        throw Malformed("Sample outside media extent")
                    offset = end; previousEnd = end
                }
            }
            if (sample.toLong() != sampleCount) throw Malformed("Missing samples in chunk map")
            return Result(classified, media, positions, timestamps, IntArray(sizes.size) { sizes[it].toInt() },
                HeaderFormatEvidence(rate.toInt(), channels, bits, mediaDuration, moov.copyOfRange(cookie.start, cookie.end)))
        } catch (e: ContainerHeaderCursor.Limit) { return Result(if (protectedFound) ContainerAdmission.Decision.Protected("MP4 protection box") else ContainerAdmission.Decision.Unqualified(e.message ?: "Movie limit")) }
        catch (e: Malformed) { return Result(if (protectedFound) ContainerAdmission.Decision.Protected("MP4 protection box") else ContainerAdmission.Decision.Corrupt(e.message ?: "Malformed movie")) }
        catch (_: ArithmeticException) { return Result(if (protectedFound) ContainerAdmission.Decision.Protected("MP4 protection box") else ContainerAdmission.Decision.Corrupt("Movie arithmetic overflow")) }
    }

    internal fun allowedTextTag(type: Long): Boolean = type in setOf(
        0xa96e616dL, // title
        0xa9415254L, // artist
        0x61415254L, // album artist
        0xa9616c62L, // album
        0xa9646179L, // date
        0xa967656eL, // genre
        0xa9746f6fL, // encoder
    )
}
