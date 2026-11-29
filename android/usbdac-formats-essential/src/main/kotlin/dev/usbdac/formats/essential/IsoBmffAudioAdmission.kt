package dev.usbdac.formats.essential

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal class UnsupportedIsoAudioMovieException : IOException("Unsupported audio movie structure")

/** Clear audio movie sample tables using the existing positional header owner. */
internal object IsoBmffAudioAdmission {
    data class Ledger(val rate: Int, val frames: Long, val packets: List<AacPacket>)
    data class UsacEdit(val startFrames: Long, val endFrames: Long)
    data class UsacLedger(val rate: Int, val channels: Int, val timescale: Long, val config: ByteArray,
        val packets: List<IsoBmffAudioPacketLocation>, val edit: UsacEdit? = null)
    class SurroundLedger(val trackId: Long, val timescale: Long, val config: SurroundIsoConfig, val identityTimeline: Boolean,
        packets: List<IsoBmffAudioPacketLocation>) {
        val packets: List<IsoBmffAudioPacketLocation> = java.util.Collections.unmodifiableList(packets.toList())
        init { require(trackId > 0 && timescale > 0 && this.packets.isNotEmpty()) }
    }
    sealed interface Result {
        data class Qualified(val ledger: Ledger) : Result
        data class UsacQualified(val ledger: UsacLedger) : Result
        data class SurroundQualified(val ledger: SurroundLedger) : Result
        data object Other : Result
        data class Protected(val reason: String) : Result
    }
    private data class Box(val type: String, val start: Int, val payload: Int, val end: Int)
    fun inspect(cursor: ContainerHeaderCursor): Result {
        fun u32(bytes: ByteArray, at: Int): Long = ByteBuffer.wrap(bytes, at, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xffffffffL
        fun boxes(bytes: ByteArray, start: Int, end: Int, depth: Int): List<Box> {
            val result = ArrayList<Box>(); var at = start
            while (at < end) {
                cursor.node(depth)
                if (end - at < 8) throw IOException("Truncated movie box")
                val raw = u32(bytes, at)
                val header = if (raw == 1L) 16 else 8
                if (end - at < header) throw IOException("Truncated movie box")
                val size = when (raw) {
                    0L -> (end - at).toLong()
                    1L -> ByteBuffer.wrap(bytes, at + 8, 8).order(ByteOrder.BIG_ENDIAN).long
                    else -> raw
                }
                if (size < header || size > end - at) throw IOException("Movie box extent")
                val next = at + size.toInt()
                result.add(Box(String(bytes, at + 4, 4, Charsets.US_ASCII), at, at + header, next)); at = next
            }
            return result
        }
        fun one(list: List<Box>, type: String): Box? = list.singleOrNull { it.type == type }
        var offset = 0L; var movie: ByteArray? = null; val media = ArrayList<LongRange>(); var unsupported = false
        while (offset < cursor.length) {
            cursor.node(0)
            if (cursor.length - offset < 8) throw IOException("Truncated movie header")
            val header = cursor.read(offset, 8); val rawSize = u32(header, 0)
            val headerSize = if (rawSize == 1L) 16 else 8
            if (cursor.length - offset < headerSize) throw IOException("Truncated movie extent")
            val size = when (rawSize) {
                0L -> cursor.length - offset
                1L -> ByteBuffer.wrap(cursor.read(offset + 8, 8)).order(ByteOrder.BIG_ENDIAN).long
                else -> rawSize
            }
            if (size < headerSize || size > cursor.length - offset) throw IOException("Movie extent")
            when (String(header, 4, 4, Charsets.US_ASCII)) {
                "moov" -> { if (movie != null || size > 2L * 1024 * 1024) return Result.Other; movie = cursor.read(offset, size.toInt()) }
                "mdat" -> if (size > headerSize) media.add((offset + headerSize)..(offset + size - 1))
                "moof", "mfra" -> {
                    unsupported = true
                    if (size <= 2L * 1024 * 1024) {
                        val fragment = cursor.read(offset, size.toInt())
                        val result = ContainerAdmission.inspectRawFragment(fragment) { cursor.node(0) }
                        if (result is ContainerAdmission.Decision.Protected) return Result.Protected(result.reason)
                    }
                }
                "pssh", "senc", "sinf", "tenc" -> return Result.Protected("Protected AMR movie")
            }
            offset += size
        }
        val bytes = movie ?: return Result.Other
        val root = boxes(bytes, 0, bytes.size, 0).singleOrNull() ?: return Result.Other
        val movieChildren = boxes(bytes, root.payload, root.end, 1)
        val tracks = movieChildren.filter { it.type == "trak" }
        if (tracks.size != 1) return Result.Other
        val track = boxes(bytes, tracks[0].payload, tracks[0].end, 2)
        val edits = track.filter { it.type == "edts" }
        if (edits.size > 1) return Result.Other
        val editBox = edits.singleOrNull()
        val edit = editBox?.let {
            val children = boxes(bytes, it.payload, it.end, 3)
            val elst = children.singleOrNull()?.takeIf { box -> box.type == "elst" } ?: return Result.Other
            if (elst.end - elst.payload != 20 || u32(bytes, elst.payload) != 0L || u32(bytes, elst.payload + 4) != 1L ||
                u32(bytes, elst.payload + 16) != 0x00010000L) return Result.Other
            val start = ByteBuffer.wrap(bytes, elst.payload + 12, 4).order(ByteOrder.BIG_ENDIAN).int
            if (start < 0) return Result.Other
            start.toLong() to u32(bytes, elst.payload + 8)
        }
        when (val protection = ContainerAdmission.inspectRawMovie(bytes, editBox?.start, onNode = { cursor.node(0) })) {
            is ContainerAdmission.Decision.Protected -> return Result.Protected(protection.reason)
            is ContainerAdmission.Decision.Corrupt -> throw IOException(protection.reason)
            is ContainerAdmission.Decision.Unqualified -> return Result.Other
            else -> Unit
        }
        if (unsupported) return Result.Other
        val mdia = one(track, "mdia") ?: return Result.Other
        val mediaBoxes = boxes(bytes, mdia.payload, mdia.end, 3)
        val handler = one(mediaBoxes, "hdlr") ?: return Result.Other
        if (handler.end - handler.payload < 12 || String(bytes, handler.payload + 8, 4, Charsets.US_ASCII) != "soun") return Result.Other
        val mdhd = one(mediaBoxes, "mdhd") ?: return Result.Other
        if (mdhd.end - mdhd.payload < 20 || u32(bytes, mdhd.payload) != 0L) return Result.Other
        val timescale = u32(bytes, mdhd.payload + 12); val duration = u32(bytes, mdhd.payload + 16)
        val minf = one(mediaBoxes, "minf") ?: return Result.Other
        val info = boxes(bytes, minf.payload, minf.end, 4)
        val dinf = one(info, "dinf") ?: return Result.Other
        val dref = one(boxes(bytes, dinf.payload, dinf.end, 5), "dref") ?: return Result.Other
        if (dref.end - dref.payload != 20 || u32(bytes, dref.payload) != 0L || u32(bytes, dref.payload + 4) != 1L ||
            u32(bytes, dref.payload + 8) != 12L ||
            String(bytes, dref.payload + 12, 4, Charsets.US_ASCII) != "url " || u32(bytes, dref.payload + 16) != 1L) return Result.Other
        val stbl = one(info, "stbl") ?: return Result.Other
        val tables = boxes(bytes, stbl.payload, stbl.end, 5)
        for (box in tables) {
            if (box.type == "senc") return Result.Protected("Encrypted sample auxiliary data")
            if (box.type in setOf("sgpd", "sbgp") && box.end - box.payload >= 8 &&
                String(bytes, box.payload + 4, 4, Charsets.US_ASCII) == "seig")
                return Result.Protected("Encrypted sample group")
            if (box.type in setOf("saiz", "saio") && box.end - box.payload >= 12 &&
                u32(bytes, box.payload) and 1L != 0L && String(bytes, box.payload + 4, 4, Charsets.US_ASCII) in setOf("cenc", "cens", "cbc1", "cbcs"))
                return Result.Protected("Encrypted sample auxiliary information")
        }
        if (tables.groupingBy { it.type }.eachCount().any { it.value > 1 }) return Result.Other
        if (tables.any { it.type !in setOf("stsd", "stts", "stsc", "stsz", "stco", "co64", "ctts") }) return Result.Other
        val stsd = one(tables, "stsd") ?: return Result.Other
        if (stsd.end - stsd.payload < 8 || u32(bytes, stsd.payload) != 0L || u32(bytes, stsd.payload + 4) != 1L) return Result.Other
        val entry = boxes(bytes, stsd.payload + 8, stsd.end, 6).singleOrNull() ?: return Result.Other
        if (entry.type == "enca") return Result.Protected("Encrypted audio sample entry")
        val usac = entry.type == "mp4a"
        val surround = entry.type in setOf("ac-3", "ec-3", "dtsc", "dtsh", "dtsl", "dtse", "mlpa")
        val rate = when (entry.type) {
            "samr" -> 8000; "sawb" -> 16000
            "mp4a" -> if (entry.end - entry.payload >= 28) (u32(bytes, entry.payload + 24) ushr 16).toInt() else return Result.Other
            "ac-3", "ec-3", "dtsc", "dtsh", "dtsl", "dtse", "mlpa" ->
                if (entry.end - entry.payload >= 28) (u32(bytes, entry.payload + 24) ushr 16).toInt() else return Result.Other
            else -> return Result.Other
        }
        if (timescale !in 1L..1000000L || entry.end - entry.payload < 28) return Result.Other
        val fields = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        val channels = fields.getShort(entry.payload + 16).toInt() and 65535
        val entryVersion = fields.getShort(entry.payload + 8).toInt() and 65535
        val childOffset = when (entryVersion) { 0 -> 28; 1 -> 44; 2 -> 64; else -> return Result.Other }
        if (entry.end - entry.payload < childOffset) return Result.Other
        val children = boxes(bytes, entry.payload + childOffset, entry.end, 7)
        if (children.any { it.type in setOf("sinf", "schm", "tenc", "senc", "pssh", "drms", "drmi", "skcr") })
            return Result.Protected("Protected audio sample entry")
        if (children.any { it.type == "uuid" }) return Result.Other
        if ((fields.getShort(entry.payload + 6).toInt() and 65535) != 1 ||
            entryVersion != 0 ||
            (!usac && !surround && (channels != 1 || u32(bytes, entry.payload + 24) != (rate.toLong() shl 16)))) return Result.Other
        // USAC output geometry is established by the decoder. The sample-entry
        // channel count and fixed-point rate are retained only as container metadata.
        val surroundConfig = if (surround) {
            val expected = when (entry.type) { "ac-3" -> "dac3"; "ec-3" -> "dec3"; "mlpa" -> "dmlp"; else -> "ddts" }
            val configBox = one(children, expected) ?: return Result.Other
            if (children.size != 1 || configBox.end - configBox.payload > 4096) return Result.Other
            val value = SurroundIsoConfig.parse(entry.type, expected, bytes.copyOfRange(configBox.payload, configBox.end)) ?: return Result.Other
            if (rate != 0 && value.sampleRate != null && rate != value.sampleRate) return Result.Other
            value
        } else null
        val config = if (usac) {
            val esds = one(children, "esds") ?: return Result.Other
            if (children.size != 1) return Result.Other
            parseUsacEsds(bytes, esds.payload, esds.end) ?: return Result.Other
        } else if (!surround) {
            val damr = one(children, "damr") ?: return Result.Other
            if (children.size != 1 || damr.end - damr.payload != 9 || bytes[damr.payload + 8].toInt() and 255 != 1) return Result.Other
            byteArrayOf()
        } else checkNotNull(surroundConfig).bytes()
        if (edit != null && !usac) return Result.Other
        fun table(type: String, width: Int): Pair<Box, Int>? {
            val box = one(tables, type) ?: return null
            if (box.end - box.payload < 8 || u32(bytes, box.payload) != 0L) throw IOException("Movie table header")
            val count = u32(bytes, box.payload + 4)
            if (count > 131072) return null
            if (count * width > box.end - box.payload - 8L) throw IOException("Movie table extent")
            return box to count.toInt()
        }
        val stsz = one(tables, "stsz") ?: return Result.Other
        if (stsz.end - stsz.payload < 12 || u32(bytes, stsz.payload) != 0L) throw IOException("Movie sample table")
        val fixed = u32(bytes, stsz.payload + 4); val count = u32(bytes, stsz.payload + 8)
        if (count > 131072) return Result.Other
        if (count == 0L || fixed == 0L && count * 4 > stsz.end - stsz.payload - 12L) throw IOException("Movie sample sizes")
        val sizes = IntArray(count.toInt())
        for (index in sizes.indices) {
            val size = if (fixed != 0L) fixed else u32(bytes, stsz.payload + 12 + index * 4)
            if (size == 0L) throw IOException("Movie sample size")
            if (size > (if (surround) 8L * 1024 * 1024 else if (usac) 1048576L else 64L)) return Result.Other
            sizes[index] = size.toInt()
        }
        val (stts, timingCount) = table("stts", 8) ?: return Result.Other
        var total = 0L; var mediaTicks = 0L; val perFrame = rate / 50
        val surroundFrameSamples = when (surroundConfig?.codec) {
            "ac3", "eac3" -> 1536
            "dts" -> 512 shl ((surroundConfig.bytes()[13].toInt() and 255) ushr 6)
            else -> null
        }
        val packetDurations = LongArray(count.toInt())
        repeat(timingCount) { index ->
            cursor.consumeWork(1); val at = stts.payload + 8 + index * 8
            val samples = u32(bytes, at); val delta = u32(bytes, at + 4)
            if (samples == 0L || delta == 0L || samples > count - total ||
                !usac && !surround && Math.multiplyExact(delta, rate.toLong()) != Math.multiplyExact(perFrame.toLong(), timescale))
                throw IOException("Movie sample timing")
            if (surroundFrameSamples != null && surroundConfig?.sampleRate != null &&
                Math.multiplyExact(delta, surroundConfig.sampleRate.toLong()) != Math.multiplyExact(surroundFrameSamples.toLong(), timescale))
                return Result.Other
            java.util.Arrays.fill(packetDurations, total.toInt(), (total + samples).toInt(), delta)
            total = Math.addExact(total, samples)
            mediaTicks = Math.addExact(mediaTicks, Math.multiplyExact(samples, delta))
        }
        if (total != count || mediaTicks != duration) return Result.Other
        val (stsc, mappingCount) = table("stsc", 12) ?: return Result.Other
        val stco = one(tables, "stco"); val co64 = one(tables, "co64")
        if ((stco == null) == (co64 == null)) return Result.Other
        val offsetTable = stco ?: checkNotNull(co64)
        val (_, chunks) = table(if (stco != null) "stco" else "co64", if (stco != null) 4 else 8) ?: return Result.Other
        if (mappingCount == 0 || chunks == 0) return Result.Other
        var previousFirst = 0L
        repeat(mappingCount) { index ->
            val first = u32(bytes, stsc.payload + 8 + index * 12)
            if (first <= previousFirst || first > chunks || index == 0 && first != 1L) throw IOException("AMR movie chunk map order")
            previousFirst = first
        }
        val packets = ArrayList<AacPacket>(sizes.size)
        val typedPackets = ArrayList<IsoBmffAudioPacketLocation>(if (usac || surround) sizes.size else 0)
        val compositionOffsets = LongArray(count.toInt())
        val ctts = one(tables, "ctts")
        if (ctts != null) {
            if (!surround || ctts.end - ctts.payload < 8) return Result.Other
            val versionFlags = u32(bytes, ctts.payload); val version = (versionFlags ushr 24).toInt()
            if (version !in 0..1 || versionFlags and 0x00ffffffL != 0L) return Result.Other
            val entries = u32(bytes, ctts.payload + 4)
            if (entries > 131072 || entries * 8 > ctts.end - ctts.payload - 8L) return Result.Other
            var index = 0
            repeat(entries.toInt()) { row ->
                cursor.consumeWork(1)
                val pos = ctts.payload + 8 + row * 8; val samples = u32(bytes, pos)
                if (samples == 0L || samples > count - index) throw IOException("Movie composition count")
                val delta = if (version == 0) u32(bytes, pos + 4) else ByteBuffer.wrap(bytes, pos + 4, 4).order(ByteOrder.BIG_ENDIAN).int.toLong()
                java.util.Arrays.fill(compositionOffsets, index, index + samples.toInt(), delta)
                index += samples.toInt()
            }
            if (index != count.toInt()) throw IOException("Movie composition extent")
        }
        var sample = 0; var mapping = 0; var lastEnd = -1L; var mediaIndex = 0; var decodeTime = 0L; var identityTimeline = true
        for (chunk in 1..chunks) {
            while (mapping + 1 < mappingCount && u32(bytes, stsc.payload + 8 + (mapping + 1) * 12) <= chunk) mapping++
            val map = stsc.payload + 8 + mapping * 12
            val firstChunk = u32(bytes, map); val samplesPerChunk = u32(bytes, map + 4); val description = u32(bytes, map + 8)
            if (firstChunk == 0L || firstChunk > chunk || samplesPerChunk == 0L || description != 1L || samplesPerChunk > count - sample)
                throw IOException("AMR movie chunk map")
            var position = if (stco != null) u32(bytes, offsetTable.payload + 8 + (chunk - 1) * 4)
                else ByteBuffer.wrap(bytes, offsetTable.payload + 8 + (chunk - 1) * 8, 8).order(ByteOrder.BIG_ENDIAN).long
            if (position < 0) throw IOException("Movie chunk offset exceeds signed range")
            repeat(samplesPerChunk.toInt()) {
                cursor.consumeWork(1); val size = sizes[sample]; val end = Math.addExact(position, size.toLong())
                if (position < lastEnd) throw IOException("Overlapping or reordered AMR movie samples")
                while (mediaIndex < media.size && position > media[mediaIndex].last) mediaIndex++
                if (mediaIndex == media.size || position < media[mediaIndex].first || end - 1 > media[mediaIndex].last)
                    throw IOException("AMR packet outside media")
                if (usac || surround) {
                    val delta = packetDurations[sample]
                    val pts = Math.addExact(decodeTime, compositionOffsets[sample])
                    if (pts != decodeTime) identityTimeline = false
                    typedPackets.add(IsoBmffAudioPacketLocation(position, size, pts, decodeTime, delta, 0))
                    decodeTime = Math.addExact(decodeTime, delta)
                } else packets.add(AacPacket(position, size, sample.toLong() * perFrame, perFrame))
                sample++; position = end
                lastEnd = end
            }
        }
        if (sample != count.toInt()) throw IOException("AMR movie sample count")
        if (surround) {
            val tkhd = one(track, "tkhd") ?: return Result.Other
            if (tkhd.end - tkhd.payload < 20 || u32(bytes, tkhd.payload) ushr 24 != 0L) return Result.Other
            val trackId = u32(bytes, tkhd.payload + 12)
            if (trackId == 0L) return Result.Other
            return Result.SurroundQualified(SurroundLedger(trackId, timescale, checkNotNull(surroundConfig), identityTimeline, typedPackets))
        }
        val usacEdit = if (usac && edit != null) {
            val mvhd = one(movieChildren, "mvhd") ?: return Result.Other
            if (mvhd.end - mvhd.payload < 20 || u32(bytes, mvhd.payload) != 0L) return Result.Other
            val movieScale = u32(bytes, mvhd.payload + 12)
            val tkhd = one(track, "tkhd") ?: return Result.Other
            if (tkhd.end - tkhd.payload < 24 || u32(bytes, tkhd.payload) ushr 24 != 0L ||
                u32(bytes, mvhd.payload + 16) != edit.second || u32(bytes, tkhd.payload + 20) != edit.second) return Result.Other
            val profile = UsacMetadataFreeProfile.inspect(config) ?: return Result.Other
            if (movieScale == 0L || timescale != profile.sampleRateHz.toLong() || typedPackets.size < 2 ||
                rate != profile.sampleRateHz || channels != profile.channels) return Result.Other
            val scaled = try { Math.multiplyExact(edit.second, timescale) } catch (_: ArithmeticException) { return Result.Other }
            if (scaled % movieScale != 0L) return Result.Other
            val end = try { Math.addExact(edit.first, scaled / movieScale) } catch (_: ArithmeticException) { return Result.Other }
            val latestPrerollIndex = minOf(4, typedPackets.lastIndex)
            if (edit.first >= typedPackets[latestPrerollIndex].pts || end <= typedPackets.last().pts || end > decodeTime || edit.first >= end)
                return Result.Other
            // This is the pinned extractor's one-edit gapless branch, without
            // whole trailing discarded AUs or rounding tolerance.
            if (edit.first == 0L && end == decodeTime) null else UsacEdit(edit.first, end)
        } else null
        return if (usac) Result.UsacQualified(UsacLedger(rate, channels, timescale, config, typedPackets, usacEdit))
            else Result.Qualified(Ledger(rate, Math.multiplyExact(count, perFrame.toLong()), packets))
    }

    /** ISO ES/DecoderConfig descriptors containing one USAC AudioSpecificConfig. */
    private fun parseUsacEsds(bytes: ByteArray, start: Int, end: Int): ByteArray? {
        if (end - start < 4 || (start until start + 4).any { bytes[it] != 0.toByte() }) return null
        var position = start + 4
        fun descriptor(tag: Int, parentEnd: Int): Int {
            if (position >= parentEnd || bytes[position++].toInt() and 255 != tag) throw UnsupportedIsoAudioMovieException()
            var length = 0; var done = false
            repeat(4) {
                if (!done) {
                    if (position >= parentEnd) throw UnsupportedIsoAudioMovieException()
                    val value = bytes[position++].toInt() and 255
                    length = (length shl 7) or (value and 127); done = value and 128 == 0
                }
            }
            if (!done || length > parentEnd - position) throw UnsupportedIsoAudioMovieException()
            return position + length
        }
        val esEnd = descriptor(3, end)
        if (esEnd - position < 3 || bytes[position + 2] != 0.toByte()) return null
        position += 3
        val decoderEnd = descriptor(4, esEnd)
        if (decoderEnd - position < 13 || bytes[position].toInt() and 255 != 0x40 || bytes[position + 1].toInt() and 255 != 0x15) return null
        position += 13
        val configEnd = descriptor(5, decoderEnd)
        val config = bytes.copyOfRange(position, configEnd)
        if (config.size < 2 || config.size > 1048576 || config[0].toInt() and 0xf8 != 0xf8 ||
            (((config[0].toInt() and 7) shl 3) or ((config[1].toInt() and 255) ushr 5)) != 10) return null
        if (configEnd != decoderEnd) return null
        position = decoderEnd
        val slEnd = descriptor(6, esEnd)
        if (slEnd != esEnd || slEnd - position != 1 || bytes[position].toInt() and 255 != 2 || esEnd != end) return null
        return config
    }
}
