package dev.usbdac.formats.essential

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Inert, bounded one-track AAC-LC movie proof; no decoder or routing registration. */
internal object AacMovAdmission {
    private class Bad(message: String) : Exception(message)
    private data class Box(val kind: String, val start: Int, val payload: Int, val end: Int)
    fun inspect(cursor: ContainerHeaderCursor): AacAdmissionResult {
        var protection = false
        fun u32(bytes: ByteArray, at: Int): Long = ByteBuffer.wrap(bytes, at, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xffffffffL
        fun boxes(bytes: ByteArray, start: Int, end: Int, depth: Int): List<Box> {
            var p = start; val result = ArrayList<Box>()
            while (p < end) {
                cursor.node(depth)
                if (end - p < 8) throw Bad("truncated box")
                val n = u32(bytes, p)
                if (n < 8 || n > end - p) throw Bad("box bounds")
                val next = p + n.toInt(); result += Box(String(bytes, p + 4, 4, Charsets.ISO_8859_1), p, p + 8, next); p = next
            }
            return result
        }
        fun one(list: List<Box>, kind: String) = list.singleOrNull { it.kind == kind } ?: throw Bad("missing or duplicate $kind")
        try {
            var at = 0L; var movie: ByteArray? = null; var ftyp = false; var unsupported = false; val media = ArrayList<LongRange>()
            while (at < cursor.length) {
                cursor.node(0)
                if (cursor.length - at < 8) throw Bad("top-level box")
                val h = cursor.read(at, 8); val size = u32(h, 0); val type = String(h, 4, 4, Charsets.US_ASCII)
                if (size < 8 || size > cursor.length - at) throw Bad("top-level extent")
                when (type) {
                    "ftyp" -> { if (ftyp || size < 16 || size > 1048576) throw Bad("ftyp"); ftyp = true; cursor.read(at, size.toInt()) }
                    "moov" -> {
                        if (movie != null || size > 4L * 1024 * 1024) return AacAdmissionResult.Unqualified("movie metadata size")
                        movie = cursor.read(at, size.toInt())
                        val verdict = ContainerAdmission.inspectRawMovie(movie!!, onNode = { cursor.node(0) })
                        if (verdict is ContainerAdmission.Decision.Protected) protection = true
                        if (verdict is ContainerAdmission.Decision.Corrupt) throw Bad(verdict.reason)
                    }
                    "mdat" -> { if (size <= 8) throw Bad("empty media"); media += (at + 8)..(at + size - 1) }
                    "moof", "mfra" -> {
                        if (size > 4L * 1024 * 1024) return AacAdmissionResult.Unqualified("fragment metadata size")
                        if (ContainerAdmission.inspectRawFragment(cursor.read(at, size.toInt())) { cursor.node(0) } is ContainerAdmission.Decision.Protected) protection = true
                        unsupported = true
                    }
                    "pssh", "senc", "sinf", "tenc" -> protection = true
                    "free", "skip", "wide" -> Unit
                    else -> unsupported = true
                }
                at += size
            }
            if (protection) return AacAdmissionResult.Protected("movie protection")
            if (unsupported || media.size > 1) return AacAdmissionResult.Unqualified("unsupported movie structure")
            if (!ftyp || media.isEmpty()) throw Bad("missing movie media")
            val m = movie ?: throw Bad("missing movie")
            val root = boxes(m, 0, m.size, 0).singleOrNull() ?: throw Bad("movie root")
            val top = boxes(m, root.payload, root.end, 1)
            if (top.any { it.kind !in setOf("mvhd", "trak", "udta", "free") } || top.count { it.kind == "udta" } > 1)
                return AacAdmissionResult.Unqualified("movie metadata structure")
            top.singleOrNull { it.kind == "udta" }?.let { udta ->
                val metadata = boxes(m, udta.payload, udta.end, 2)
                if (metadata.size != 1 || metadata[0].kind != "meta") return AacAdmissionResult.Unqualified("movie user metadata")
                val meta = metadata[0]
                if (meta.end - meta.payload < 4 || u32(m, meta.payload) != 0L) throw Bad("movie meta header")
                val fields = boxes(m, meta.payload + 4, meta.end, 3)
                val handler = one(fields, "hdlr"); val list = one(fields, "ilst")
                if (fields.size != 2 || handler.end - handler.payload !in 25..26 || u32(m, handler.payload) != 0L ||
                    String(m, handler.payload + 8, 4, Charsets.US_ASCII) != "mdir" || String(m, handler.payload + 12, 4, Charsets.US_ASCII) != "appl")
                    return AacAdmissionResult.Unqualified("movie metadata handler")
                val items = boxes(m, list.payload, list.end, 4); if (items.size > 64) return AacAdmissionResult.Unqualified("movie metadata count")
                var totalText = 0
                for (item in items) {
                    if (!MovHeaderScan.allowedTextTag(u32(m, item.start + 4))) return AacAdmissionResult.Unqualified("movie metadata tag")
                    val value = boxes(m, item.payload, item.end, 5).singleOrNull() ?: return AacAdmissionResult.Unqualified("movie metadata value")
                    val length = value.end - value.payload - 8
                    if (value.kind != "data" || length !in 0..1024 || u32(m, value.payload) != 1L || u32(m, value.payload + 4) != 0L)
                        return AacAdmissionResult.Unqualified("movie metadata text")
                    totalText += length; if (totalText > 16384) return AacAdmissionResult.Unqualified("movie metadata size")
                    cursor.consumeWork(length.toLong())
                    try { Charsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                        .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT).decode(ByteBuffer.wrap(m, value.payload + 8, length)) }
                    catch (_: java.nio.charset.CharacterCodingException) { throw Bad("invalid movie text") }
                }
            }
            val mvhd = one(top, "mvhd"); val trak = one(top, "trak")
            if (top.count { it.kind == "trak" } != 1 || mvhd.end - mvhd.payload < 20 || u32(m, mvhd.payload) != 0L) throw Bad("movie header")
            val movieScale = u32(m, mvhd.payload + 12)
            val track = boxes(m, trak.payload, trak.end, 2)
            val tkhd = one(track, "tkhd")
            if (tkhd.end - tkhd.payload < 24 || (u32(m, tkhd.payload) ushr 24) != 0L) return AacAdmissionResult.Unqualified("track header version")
            if (track.any { it.kind !in setOf("tkhd", "edts", "mdia", "free") }) return AacAdmissionResult.Unqualified("track metadata")
            val mdia = one(track, "mdia"); val mediaChildren = boxes(m, mdia.payload, mdia.end, 3)
            if (mediaChildren.any { it.kind !in setOf("mdhd", "hdlr", "minf", "free") }) return AacAdmissionResult.Unqualified("media metadata")
            val mdhd = one(mediaChildren, "mdhd"); val hdlr = one(mediaChildren, "hdlr")
            if (mdhd.end - mdhd.payload < 20 || u32(m, mdhd.payload) != 0L || u32(m, mdhd.payload + 12) != 48000L ||
                hdlr.end - hdlr.payload < 12 || String(m, hdlr.payload + 8, 4, Charsets.US_ASCII) != "soun")
                return AacAdmissionResult.Unqualified("movie timebase or track")
            val mediaDuration = u32(m, mdhd.payload + 16)
            val edts = one(track, "edts"); val edit = one(boxes(m, edts.payload, edts.end, 3), "elst")
            if (movieScale == 0L || edit.end - edit.payload != 20 || u32(m, edit.payload) != 0L || u32(m, edit.payload + 4) != 1L || u32(m, edit.payload + 16) != 0x10000L)
                return AacAdmissionResult.Unqualified("movie edit")
            val editDuration = u32(m, edit.payload + 8)
            if (u32(m, mvhd.payload + 16) != editDuration || u32(m, tkhd.payload + 20) != editDuration) return AacAdmissionResult.Unqualified("movie track duration mismatch")
            val signedStart = ByteBuffer.wrap(m, edit.payload + 12, 4).order(ByteOrder.BIG_ENDIAN).int
            val scaled = Math.multiplyExact(editDuration, 48000L)
            if (signedStart < 0 || scaled % movieScale != 0L) return AacAdmissionResult.Unqualified("movie edit interval")
            val audible = scaled / movieScale
            val minf = one(mediaChildren, "minf"); val info = boxes(m, minf.payload, minf.end, 4)
            if (info.any { it.kind !in setOf("smhd", "dinf", "stbl", "free") }) return AacAdmissionResult.Unqualified("media information")
            val dref = one(boxes(m, one(info, "dinf").payload, one(info, "dinf").end, 5), "dref")
            if (dref.end - dref.payload != 20 || u32(m, dref.payload) != 0L || u32(m, dref.payload + 4) != 1L ||
                String(m, dref.payload + 12, 4, Charsets.US_ASCII) != "url " || u32(m, dref.payload + 16) != 1L)
                return AacAdmissionResult.Unqualified("external movie data reference")
            val stbl = one(info, "stbl"); val tables = boxes(m, stbl.payload, stbl.end, 5)
            if (tables.any { it.kind !in setOf("stsd", "stts", "stsc", "stsz", "stco") }) return AacAdmissionResult.Unqualified("optional movie tables")
            val stsd = one(tables, "stsd")
            if (stsd.end - stsd.payload < 8 || u32(m, stsd.payload) != 0L || u32(m, stsd.payload + 4) != 1L) throw Bad("stsd")
            val entry = boxes(m, stsd.payload + 8, stsd.end, 6).singleOrNull() ?: throw Bad("sample entry")
            if (entry.kind != "mp4a" || entry.end - entry.payload < 28) return AacAdmissionResult.Unqualified("sample entry")
            val short = ByteBuffer.wrap(m).order(ByteOrder.BIG_ENDIAN)
            val channels = short.getShort(entry.payload + 16).toInt()
            if (channels !in 1..2 || short.getShort(entry.payload + 6).toInt() != 1 || short.getShort(entry.payload + 8).toInt() != 0 || u32(m, entry.payload + 24) != (48000L shl 16))
                return AacAdmissionResult.Unqualified("sample entry geometry")
            val entryChildren = boxes(m, entry.payload + 28, entry.end, 7)
            if (entryChildren.any { it.kind in setOf("sinf", "schm", "tenc", "senc", "pssh", "enca") })
                return AacAdmissionResult.Protected("AAC protected sample entry")
            if (entryChildren.size != 1 || entryChildren[0].kind != "esds") return AacAdmissionResult.Unqualified("AAC sample entry metadata")
            val esds = entryChildren[0]
            val asc = parseEsds(m, esds.payload, esds.end, channels)
            fun table(kind: String, width: Int): Pair<Box, Int> {
                val b = one(tables, kind)
                if (b.end - b.payload < 8 || u32(m, b.payload) != 0L) throw Bad("$kind header")
                val n = u32(m, b.payload + 4)
                if (n > 131072 || n * width > b.end - b.payload - 8L) throw Bad("$kind bounds")
                return b to n.toInt()
            }
            val sizesBox = one(tables, "stsz")
            if (sizesBox.end - sizesBox.payload < 12 || u32(m, sizesBox.payload) != 0L) throw Bad("stsz")
            val fixed = u32(m, sizesBox.payload + 4); val count = u32(m, sizesBox.payload + 8)
            if (count !in 1..131072 || (fixed == 0L && count * 4 > sizesBox.end - sizesBox.payload - 12L)) throw Bad("sample sizes")
            val sizes = IntArray(count.toInt()) { i -> (if (fixed != 0L) fixed else u32(m, sizesBox.payload + 12 + i * 4)).also { if (it !in 1..1048576) throw Bad("AAC packet size") }.toInt() }
            val (stts, tsCount) = table("stts", 8); var total = 0L
            repeat(tsCount) { i -> cursor.consumeWork(1); val p = stts.payload + 8 + i * 8; val n = u32(m, p); val delta = u32(m, p + 4); if (n == 0L || delta != 1024L) throw Bad("AAC timing"); total = Math.addExact(total, n) }
            if (total != count || Math.multiplyExact(count, 1024L) != mediaDuration) throw Bad("AAC duration")
            val (stsc, mapCount) = table("stsc", 12); val (stco, chunkCount) = table("stco", 4)
            if (mapCount != 1 || chunkCount != 1 || u32(m, stsc.payload + 8) != 1L || u32(m, stsc.payload + 12) != count || u32(m, stsc.payload + 16) != 1L)
                return AacAdmissionResult.Unqualified("AAC chunk mapping")
            var position = u32(m, stco.payload + 8); val packets = ArrayList<AacPacket>(sizes.size)
            sizes.forEachIndexed { i, size ->
                cursor.consumeWork(1); val end = Math.addExact(position, size.toLong())
                if (media.none { position >= it.first && end - 1 <= it.last }) throw Bad("AAC packet outside media")
                packets += AacPacket(position, size, i * 1024L, 1024); position = end
            }
            if (audible <= 0 || signedStart.toLong() + audible > mediaDuration) throw Bad("AAC edit outside coded interval")
            return AacAdmissionResult.Qualified(AacLedger(channels, 48000, asc, mediaDuration, signedStart.toLong(), audible, packets))
        } catch (e: ContainerHeaderCursor.Limit) { return if (protection) AacAdmissionResult.Protected("movie protection") else AacAdmissionResult.Unqualified(e.message ?: "movie budget") }
        catch (e: Bad) { return if (protection) AacAdmissionResult.Protected("movie protection") else AacAdmissionResult.Corrupt(e.message ?: "movie bounds") }
        catch (_: ArithmeticException) { return AacAdmissionResult.Corrupt("movie arithmetic") }
        catch (_: IndexOutOfBoundsException) { return AacAdmissionResult.Corrupt("truncated movie") }
    }

    internal fun parseEsds(bytes: ByteArray, start: Int, end: Int, channels: Int): ByteArray {
        if (end - start < 4 || bytes.sliceArray(start until start + 4).any { it != 0.toByte() }) throw Bad("esds header")
        var p = start + 4
        fun descriptor(expected: Int): Int {
            if (p >= end || bytes[p++].toInt() and 255 != expected) throw Bad("esds tag")
            var size = 0; var terminated = false
            repeat(4) { if (!terminated) { if (p >= end) throw Bad("esds length"); val v = bytes[p++].toInt() and 255; size = (size shl 7) or (v and 127); terminated = v and 128 == 0 } }
            if (!terminated || size > end - p) throw Bad("esds extent")
            return p + size
        }
        val esEnd = descriptor(3); if (esEnd - p < 3 || bytes[p + 2].toInt() != 0) throw Bad("ES flags"); p += 3
        val decoderEnd = descriptor(4); if (decoderEnd > esEnd || decoderEnd - p < 13 || bytes[p].toInt() and 255 != 0x40 || bytes[p + 1].toInt() and 255 != 0x15) throw Bad("AAC object type"); p += 13
        val ascEnd = descriptor(5); if (ascEnd > decoderEnd) throw Bad("ASC bounds")
        val asc = bytes.copyOfRange(p, ascEnd)
        if (asc.size !in setOf(2, 5) || asc[0] != 0x11.toByte() || asc[1] != ((channels shl 3) or 0x80).toByte() ||
            (asc.size == 5 && !asc.copyOfRange(2, 5).contentEquals(byteArrayOf(0x56, 0xe5.toByte(), 0)))) throw Bad("AAC LC ASC")
        if (ascEnd != decoderEnd) throw Bad("AAC decoder descriptor tail")
        p = decoderEnd
        val slEnd = descriptor(6)
        if (slEnd != esEnd || slEnd - p != 1 || bytes[p].toInt() and 255 != 2 || esEnd != end) throw Bad("AAC SL descriptor")
        return asc
    }
}
