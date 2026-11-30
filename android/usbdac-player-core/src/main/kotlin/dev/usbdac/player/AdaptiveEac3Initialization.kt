package dev.usbdac.player

import java.security.MessageDigest

/** Bounded parsing of observed clear DASH initialization metadata only. */
internal object AdaptiveEac3Initialization {
    enum class Extension { NONE, JOC, UNKNOWN }
    data class Configuration(val trackId: Long, val timeScale: Long, val entryIndex: Int, val sampleRate: Int,
        val dataRateKbps: Int, val bitstreamId: Int, val serviceMode: Int,
        val channelsMode: Int, val lfe: Boolean, val dependentFieldRaw: Int, val locations: Int, val extension: Extension,
        val defaultDescriptionIndex: Int?, val trexDuration: Long?, val trexSize: Long?, val trexFlags: Long?, private val bytes: ByteArray,
        private val initializationHash: ByteArray) {
        fun dec3(): ByteArray = bytes.copyOf()
        fun digest(): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)
        fun initializationDigest(): ByteArray = initializationHash.copyOf()
    }
    private data class Box(val type: String, val payload: Int, val end: Int)
    private data class Trex(val description: Int, val duration: Long, val size: Long, val flags: Long)
    private class Invalid : RuntimeException()
    fun inspect(data: ByteArray): List<Configuration>? {
        if (data.size !in 8..2 * 1024 * 1024) return null
        return try {
            var nodes = 0
            fun u32(at: Int): Long {
                if (at < 0 || at > data.size - 4) throw Invalid()
                return ((data[at].toLong() and 255) shl 24) or ((data[at + 1].toLong() and 255) shl 16) or
                    ((data[at + 2].toLong() and 255) shl 8) or (data[at + 3].toLong() and 255)
            }
            fun children(start: Int, end: Int, depth: Int): List<Box> {
                if (depth > 16 || start < 0 || end > data.size || start > end) throw Invalid()
                val result = ArrayList<Box>(); var at = start
                while (at < end) {
                    if (++nodes > 8192 || end - at < 8) throw Invalid()
                    var size = u32(at); var head = 8
                    if (size == 1L) { if (end - at < 16 || u32(at + 8) != 0L) throw Invalid(); size = u32(at + 12); head = 16 }
                    if (size < head || size > end.toLong() - at) throw Invalid()
                    val type = String(data, at + 4, 4, Charsets.ISO_8859_1)
                    result.add(Box(type, at + head, at + size.toInt())); at += size.toInt()
                }
                return result
            }
            fun one(values: List<Box>, name: String): Box = values.filter { it.type == name }.singleOrNull() ?: throw Invalid()
            val roots = children(0, data.size, 0)
            if (roots.any { it.type in setOf("pssh", "senc", "sinf", "tenc") }) return null
            val moov = one(roots, "moov"); val movie = children(moov.payload, moov.end, 1)
            if (movie.any { it.type == "pssh" }) return null
            val defaults = HashMap<Long, Trex>()
            if (movie.count { it.type == "mvex" } > 1) return null
            movie.filter { it.type == "mvex" }.forEach { mvex ->
                children(mvex.payload, mvex.end, 2).filter { it.type == "trex" }.forEach { trex ->
                    if (trex.end - trex.payload != 24 || u32(trex.payload) != 0L) throw Invalid()
                    val id = u32(trex.payload + 4); val description = u32(trex.payload + 8)
                    if (id == 0L || description !in 1..64 || defaults.put(id, Trex(description.toInt(), u32(trex.payload + 12), u32(trex.payload + 16), u32(trex.payload + 20))) != null) throw Invalid()
                }
            }
            val tracks = movie.filter { it.type == "trak" }; if (tracks.size > 256) return null
            val result = ArrayList<Configuration>()
            val trackIds = HashSet<Long>()
            for (track in tracks) {
                val trak = children(track.payload, track.end, 2)
                val tkhd = one(trak, "tkhd"); if (tkhd.end - tkhd.payload < 4) throw Invalid()
                val idOffset = when (data[tkhd.payload].toInt() and 255) { 0 -> 12; 1 -> 20; else -> throw Invalid() }
                if (tkhd.end - tkhd.payload < idOffset + 4) throw Invalid()
                val id = u32(tkhd.payload + idOffset); if (id == 0L) throw Invalid()
                if (!trackIds.add(id)) throw Invalid()
                if (trak.any { it.type == "edts" }) continue
                val mdia = one(trak, "mdia"); val media = children(mdia.payload, mdia.end, 3)
                val hdlr = one(media, "hdlr"); if (hdlr.end - hdlr.payload < 12) throw Invalid()
                if (String(data, hdlr.payload + 8, 4, Charsets.ISO_8859_1) != "soun") continue
                val mdhd = one(media, "mdhd"); if (mdhd.end - mdhd.payload < 4) throw Invalid()
                val scaleOffset = when (data[mdhd.payload].toInt() and 255) { 0 -> 12; 1 -> 20; else -> throw Invalid() }
                if (mdhd.end - mdhd.payload < scaleOffset + 4) throw Invalid()
                val scale = u32(mdhd.payload + scaleOffset); if (scale == 0L) throw Invalid()
                val minf = one(media, "minf"); val stbl = one(children(minf.payload, minf.end, 4), "stbl")
                val sampleTables = children(stbl.payload, stbl.end, 5)
                if (sampleTables.any { it.type in setOf("senc", "saiz", "saio", "sbgp", "sgpd", "ctts") }) continue
                val stsd = one(sampleTables, "stsd"); if (stsd.end - stsd.payload < 8 || u32(stsd.payload) != 0L) throw Invalid()
                val count = u32(stsd.payload + 4); if (count !in 1..64) throw Invalid()
                val entries = children(stsd.payload + 8, stsd.end, 6); if (entries.size.toLong() != count) throw Invalid()
                if (entries.any { it.type == "enca" }) continue
                entries.forEachIndexed { index, entry ->
                    if (entry.type != "ec-3") return@forEachIndexed
                    if (entry.end - entry.payload < 28 || data[entry.payload + 8].toInt() != 0 || data[entry.payload + 9].toInt() != 0) return@forEachIndexed
                    val nested = children(entry.payload + 28, entry.end, 7)
                    if (nested.any { it.type in setOf("sinf", "tenc", "pssh") }) return@forEachIndexed
                    val dec3 = nested.filter { it.type == "dec3" }.singleOrNull() ?: return@forEachIndexed
                    if (dec3.end - dec3.payload !in 5..65536) return@forEachIndexed
                    val bytes = data.copyOfRange(dec3.payload, dec3.end)
                    // One independent presentation; unsupported extension syntax stays unavailable.
                    if (bytes[1].toInt() and 7 != 0) return@forEachIndexed
                    val frequency = (bytes[2].toInt() and 255) ushr 6; val bsid = ((bytes[2].toInt() and 255) ushr 1) and 31
                    if (frequency >= 3 || bsid !in 11..16 || bytes[2].toInt() and 1 != 0 || bytes[4].toInt() and 0xe0 != 0) return@forEachIndexed
                    val mode = ((bytes[3].toInt() and 255) ushr 1) and 7; val lfe = bytes[3].toInt() and 1 != 0
                    val deps = ((bytes[4].toInt() and 255) ushr 1) and 15
                    if (deps > 0 && bytes.size < 6) return@forEachIndexed
                    if (deps == 0 && bytes[4].toInt() and 1 != 0) return@forEachIndexed
                    val required = if (deps > 0) 6 else 5
                    val extension = when {
                        bytes.size == required -> Extension.NONE
                        bytes.size == required + 2 && (bytes[required].toInt() and 255) == 1 -> Extension.JOC
                        else -> Extension.UNKNOWN
                    }
                    val locations = if (deps == 0) 0 else ((bytes[4].toInt() and 1) shl 8) or (bytes[5].toInt() and 255)
                    val dataRate = ((bytes[0].toInt() and 255) shl 5) or ((bytes[1].toInt() and 255) ushr 3)
                    val service = ((bytes[3].toInt() and 255) ushr 4) and 7
                    val trex = defaults[id]
                    result.add(Configuration(id, scale, index + 1, intArrayOf(48000, 44100, 32000)[frequency], dataRate, bsid, service, mode, lfe, deps, locations, extension,
                        trex?.description, trex?.duration, trex?.size, trex?.flags, bytes, MessageDigest.getInstance("SHA-256").digest(data)))
                }
            }
            if (result.isEmpty()) null else result
        } catch (_: Invalid) { null } catch (_: IndexOutOfBoundsException) { null } catch (_: ArithmeticException) { null }
    }
}
