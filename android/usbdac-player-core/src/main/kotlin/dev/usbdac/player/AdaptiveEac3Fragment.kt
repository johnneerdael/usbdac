package dev.usbdac.player

/** Bounded structural moof receipt. It never interprets or decrypts mdat. */
internal object AdaptiveEac3Fragment {
    data class Sample(val ordinal: Int, val duration: Long?, val size: Long?, val flags: Long?)
    data class Run(val trackId: Long, val descriptionIndex: Int?, val baseOffset: Long, val dataOffset: Int,
        val decodeTime: Long, val defaultDuration: Long?, val defaultSize: Long?, val defaultFlags: Long?,
        val firstSampleFlags: Long?, val samples: List<Sample>)
    data class ResolvedSample(val ordinal: Int, val decodeTime: Long, val duration: Long, val absoluteOffset: Long, val size: Int, val flags: Long)
    private data class Box(val type: String, val payload: Int, val end: Int)
    private class Invalid : RuntimeException()
    fun inspect(bytes: ByteArray, absoluteMoofOffset: Long): List<Run>? {
        if (bytes.size !in 8..2 * 1024 * 1024 || absoluteMoofOffset < 0) return null
        return try {
            var nodes = 0
            fun u32(at: Int): Long {
                if (at < 0 || at > bytes.size - 4) throw Invalid()
                return ((bytes[at].toLong() and 255) shl 24) or ((bytes[at + 1].toLong() and 255) shl 16) or
                    ((bytes[at + 2].toLong() and 255) shl 8) or (bytes[at + 3].toLong() and 255)
            }
            fun u64(at: Int): Long { val hi = u32(at); val lo = u32(at + 4); if (hi > Int.MAX_VALUE) throw Invalid(); return (hi shl 32) or lo }
            fun boxes(start: Int, end: Int, depth: Int): List<Box> {
                if (depth > 16 || start < 0 || end > bytes.size || start > end) throw Invalid()
                val result = ArrayList<Box>(); var at = start
                while (at < end) {
                    if (++nodes > 8192 || end - at < 8) throw Invalid()
                    var size = u32(at); var head = 8
                    if (size == 1L) { if (end - at < 16 || u32(at + 8) != 0L) throw Invalid(); size = u32(at + 12); head = 16 }
                    if (size < head || size > end.toLong() - at) throw Invalid()
                    result.add(Box(String(bytes, at + 4, 4, Charsets.ISO_8859_1), at + head, at + size.toInt())); at += size.toInt()
                }
                return result
            }
            fun one(values: List<Box>, type: String) = values.filter { it.type == type }.singleOrNull() ?: throw Invalid()
            val outer = boxes(0, bytes.size, 0).singleOrNull()?.takeIf { it.type == "moof" } ?: return null
            val moof = boxes(outer.payload, outer.end, 1)
            if (moof.any { it.type in setOf("senc", "saiz", "saio", "pssh") }) return null
            val trafs = moof.filter { it.type == "traf" }; if (trafs.isEmpty() || trafs.size > 256) return null
            val tracks = HashSet<Long>(); val result = ArrayList<Run>(); var totalSamples = 0
            for (traf in trafs) {
                val parts = boxes(traf.payload, traf.end, 2)
                if (parts.any { it.type in setOf("senc", "saiz", "saio", "sbgp", "sgpd", "uuid") }) return null
                val tfhd = one(parts, "tfhd"); if (tfhd.end - tfhd.payload < 8) throw Invalid()
                val full = u32(tfhd.payload); if (full ushr 24 != 0L) return null
                val flags = full.toInt() and 0x00ffffff
                if (flags and 0x010000 != 0 || flags and 0xfdffc4 != 0) return null
                var at = tfhd.payload + 4; val id = u32(at); at += 4
                if (id == 0L || !tracks.add(id)) return null
                val base = if (flags and 1 != 0) { val value = u64(at); at += 8; value }
                    else if (flags and 0x020000 != 0) absoluteMoofOffset else return null
                val description = if (flags and 2 != 0) { val value = u32(at); at += 4; if (value !in 1..64) return null; value.toInt() } else null
                val duration = if (flags and 8 != 0) { val value = u32(at); at += 4; value } else null
                val size = if (flags and 16 != 0) { val value = u32(at); at += 4; value } else null
                val defaultFlags = if (flags and 32 != 0) { val value = u32(at); at += 4; value } else null
                if (at != tfhd.end) return null
                val tfdt = one(parts, "tfdt"); if (tfdt.end - tfdt.payload < 8) return null
                val version = u32(tfdt.payload) ushr 24
                val tfdtSize = when (version) { 0L -> 8; 1L -> 12; else -> return null }
                if (tfdt.end - tfdt.payload != tfdtSize) return null
                val decode = when (version) { 0L -> u32(tfdt.payload + 4); 1L -> u64(tfdt.payload + 4); else -> return null }
                val truns = parts.filter { it.type == "trun" }; if (truns.size != 1) return null
                val trun = truns.single(); if (trun.end - trun.payload < 12) return null
                val trunFull = u32(trun.payload); val trunVersion = trunFull ushr 24
                if (trunVersion > 1) return null
                val tf = trunFull.toInt() and 0x00ffffff
                if (tf and 1 == 0 || tf and 0xfff0fa != 0) return null
                val count = u32(trun.payload + 4); if (count !in 1..8192 || count > 8192 - totalSamples) return null
                totalSamples += count.toInt(); at = trun.payload + 8
                val dataOffset = u32(at).toInt(); at += 4
                val firstFlags = if (tf and 4 != 0) { val value = u32(at); at += 4; value } else null
                if (firstFlags != null && tf and 0x400 != 0) return null
                val samples = ArrayList<Sample>(count.toInt())
                repeat(count.toInt()) { ordinal ->
                    val d = if (tf and 0x100 != 0) { val value = u32(at); at += 4; value } else duration
                    val s = if (tf and 0x200 != 0) { val value = u32(at); at += 4; value } else size
                    val f = if (tf and 0x400 != 0) { val value = u32(at); at += 4; value } else null
                    if (tf and 0x800 != 0) { if (u32(at) != 0L) throw Invalid(); at += 4 }
                    if (d != null && d == 0L || s != null && s == 0L) throw Invalid()
                    samples.add(Sample(ordinal, d, s, f))
                }
                if (at != trun.end) return null
                result.add(Run(id, description, base, dataOffset, decode, duration, size, defaultFlags, firstFlags, samples))
            }
            result
        } catch (_: Invalid) { null } catch (_: IndexOutOfBoundsException) { null } catch (_: ArithmeticException) { null }
    }

    /** Resolve exact default precedence only against the matching initialization track. */
    fun resolve(run: Run, config: AdaptiveEac3Initialization.Configuration): List<ResolvedSample>? {
        if (run.trackId != config.trackId || (run.descriptionIndex ?: config.defaultDescriptionIndex) != config.entryIndex) return null
        return try {
            var offset = Math.addExact(run.baseOffset, run.dataOffset.toLong())
            if (offset < 0) return null
            var time = run.decodeTime
            val result = ArrayList<ResolvedSample>(run.samples.size)
            for (sample in run.samples) {
                val duration = sample.duration ?: run.defaultDuration ?: config.trexDuration ?: return null
                val size = sample.size ?: run.defaultSize ?: config.trexSize ?: return null
                val flags = sample.flags ?: (if (sample.ordinal == 0) run.firstSampleFlags else null) ?: run.defaultFlags ?: config.trexFlags ?: return null
                if (duration <= 0 || size !in 1..(1024 * 1024).toLong()) return null
                result.add(ResolvedSample(sample.ordinal, time, duration, offset, size.toInt(), flags))
                offset = Math.addExact(offset, size); time = Math.addExact(time, duration)
            }
            result
        } catch (_: ArithmeticException) { null }
    }
}
