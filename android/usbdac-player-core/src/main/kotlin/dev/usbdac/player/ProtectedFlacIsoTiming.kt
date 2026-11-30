package dev.usbdac.player

import java.math.BigInteger

/** Metadata-only ISO timing. A caller must independently bind bytes to the actual stock source. */
internal object ProtectedFlacIsoTiming {
    internal class Table(val trackId: Long, val timeScale: Int, val sampleRate: Int, val channels: Int,
        config: ByteArray, units: List<FlacIndexedAccessUnit>, timestampOrdinals: Map<Long, Int>) {
        private val configuration = config.copyOf()
        val units: List<FlacIndexedAccessUnit> = java.util.Collections.unmodifiableList(units.toList())
        private val ordinals: Map<Long, Int> = java.util.Collections.unmodifiableMap(timestampOrdinals.toMap())
        private val timingDigest: ByteArray = java.security.MessageDigest.getInstance("SHA-256").let { digest ->
            val wire = java.nio.ByteBuffer.allocate(28).order(java.nio.ByteOrder.BIG_ENDIAN)
            this.units.forEach { unit ->
                wire.clear(); wire.putLong(unit.ptsTicks).putLong(unit.durationTicks).putLong(unit.firstFrame).putInt(unit.frameCount)
                digest.update(wire.array())
            }
            digest.digest()
        }
        fun configuration(): ByteArray = configuration.copyOf()
        fun ordinal(timeUs: Long): Int? = ordinals[timeUs]
        fun sameTiming(other: Table): Boolean = trackId == other.trackId && timeScale == other.timeScale && sampleRate == other.sampleRate &&
            channels == other.channels && configuration.contentEquals(other.configuration) && timingDigest.contentEquals(other.timingDigest)
    }
    private data class Box(val type: String, val start: Int, val payload: Int, val end: Int)
    private class Invalid : RuntimeException()
    private const val MAX_BYTES = 4 * 1024 * 1024
    private const val MAX_BOXES = 4096
    private const val MAX_UNITS = 131_072

    /** Input is one complete moov box; media payload and keys are never requested or inspected. */
    fun inspect(moov: ByteArray): Table? {
        return try {
        if (moov.size !in 8..MAX_BYTES) return null
        var work = 0
        fun u32(at: Int): Long {
            if (at < 0 || at > moov.size - 4) throw Invalid()
            return ((moov[at].toLong() and 255) shl 24) or ((moov[at + 1].toLong() and 255) shl 16) or
                ((moov[at + 2].toLong() and 255) shl 8) or (moov[at + 3].toLong() and 255)
        }
        fun boxes(from: Int, end: Int): List<Box> {
            if (from < 0 || end > moov.size || from > end) throw Invalid()
            val result = ArrayList<Box>(); var at = from
            while (at < end) {
                if (++work > MAX_BOXES || end - at < 8) throw Invalid()
                var size = u32(at); var header = 8
                if (size == 1L) {
                    if (end - at < 16 || u32(at + 8) != 0L) throw Invalid()
                    size = u32(at + 12); header = 16
                }
                if (size < header || size > end.toLong() - at) throw Invalid()
                val type = String(moov, at + 4, 4, Charsets.ISO_8859_1)
                result.add(Box(type, at, at + header, at + size.toInt())); at += size.toInt()
            }
            return result
        }
        fun one(list: List<Box>, name: String): Box = list.filter { it.type == name }.singleOrNull() ?: throw Invalid()
        val outer = boxes(0, moov.size).singleOrNull()?.takeIf { it.type == "moov" } ?: return null
        val children = boxes(outer.payload, outer.end)
        // Ordinary udta/meta tags are allowed: pinned Mp4Extractor applies gapless
        // metadata to Format, and the selected Format must independently report zero trim.
        if (children.any { it.type == "mvex" }) return null
        val tracks = children.filter { it.type == "trak" }
        if (tracks.size != 1) return null
        val trak = boxes(tracks.single().payload, tracks.single().end)
        if (trak.any { it.type == "edts" }) return null
        val tkhd = one(trak, "tkhd")
        if (tkhd.end - tkhd.payload < 4) return null
        val trackOffset = when (moov[tkhd.payload].toInt() and 255) { 0 -> 12; 1 -> 20; else -> return null }
        if (tkhd.end - tkhd.payload < trackOffset + 4) return null
        val trackId = u32(tkhd.payload + trackOffset).takeIf { it > 0 } ?: return null
        val mdia = one(trak, "mdia"); val media = boxes(mdia.payload, mdia.end)
        val hdlr = one(media, "hdlr")
        if (hdlr.end - hdlr.payload < 12 || String(moov, hdlr.payload + 8, 4, Charsets.ISO_8859_1) != "soun") return null
        val mdhd = one(media, "mdhd")
        val version = moov[mdhd.payload].toInt() and 255
        val scaleOffset = when (version) { 0 -> 12; 1 -> 20; else -> return null }
        if (mdhd.end - mdhd.payload < scaleOffset + 4) return null
        val timeScale = u32(mdhd.payload + scaleOffset).takeIf { it in 1..Int.MAX_VALUE.toLong() }?.toInt() ?: return null
        val minf = one(media, "minf"); val stbl = one(boxes(minf.payload, minf.end), "stbl"); val tables = boxes(stbl.payload, stbl.end)
        if (tables.any { it.type in setOf("ctts", "sbgp", "sgpd") }) return null
        val stsd = one(tables, "stsd"); if (stsd.end - stsd.payload < 8 || u32(stsd.payload + 4) != 1L) return null
        val sample = boxes(stsd.payload + 8, stsd.end).singleOrNull() ?: return null
        if (sample.type !in setOf("fLaC", "enca") || sample.end - sample.payload < 28 || (moov[sample.payload + 8].toInt() and 255) != 0 || (moov[sample.payload + 9].toInt() and 255) != 0) return null
        val extension = boxes(sample.payload + 28, sample.end)
        if (sample.type == "enca") {
            val sinf = one(extension, "sinf"); val protection = boxes(sinf.payload, sinf.end)
            val original = one(protection, "frma")
            if (original.end - original.payload != 4 || String(moov, original.payload, 4, Charsets.ISO_8859_1) != "fLaC") return null
        }
        val dfla = one(extension, "dfLa")
        if (dfla.end - dfla.payload < 42 || u32(dfla.payload) != 0L) return null
        val meta = dfla.payload + 4
        if ((moov[meta].toInt() and 0x7f) != 0 || ((moov[meta + 1].toInt() and 255) shl 16 or ((moov[meta + 2].toInt() and 255) shl 8) or (moov[meta + 3].toInt() and 255)) != 34) return null
        val info = meta + 4
        val sampleRate = ((moov[info + 10].toInt() and 255) shl 12) or ((moov[info + 11].toInt() and 255) shl 4) or ((moov[info + 12].toInt() and 255) ushr 4)
        val channels = ((moov[info + 12].toInt() and 14) ushr 1) + 1
        val totalSamples = ((moov[info + 13].toLong() and 15L) shl 32) or u32(info + 14)
        if (sampleRate !in 1..768_000 || channels !in 1..8) return null
        val sizes = one(tables, "stsz"); if (sizes.end - sizes.payload < 12) return null
        if (u32(sizes.payload) != 0L) return null
        val sampleCount = u32(sizes.payload + 8).takeIf { it in 1..MAX_UNITS.toLong() }?.toInt() ?: return null
        val constantSize = u32(sizes.payload + 4)
        val expectedSizeBytes = if (constantSize == 0L) sampleCount.toLong() * 4 else 0L
        if (sizes.end.toLong() - (sizes.payload + 12) != expectedSizeBytes) return null
        val timing = one(tables, "stts"); if (timing.end - timing.payload < 8) return null
        if (u32(timing.payload) != 0L) return null
        val runs = u32(timing.payload + 4).takeIf { it in 1..MAX_UNITS.toLong() }?.toInt() ?: return null
        if (timing.end.toLong() - (timing.payload + 8) != runs.toLong() * 8) return null
        val result = ArrayList<FlacIndexedAccessUnit>(sampleCount); var pts = 0L; var frame = 0L
        repeat(runs) { run ->
            val offset = timing.payload + 8 + run * 8; val count = u32(offset); val duration = u32(offset + 4)
            if (count == 0L || duration == 0L || count > sampleCount - result.size) throw Invalid()
            val numer = BigInteger.valueOf(duration).multiply(BigInteger.valueOf(sampleRate.toLong()))
            val divided = numer.divideAndRemainder(BigInteger.valueOf(timeScale.toLong()))
            if (divided[1] != BigInteger.ZERO || divided[0] <= BigInteger.ZERO || divided[0] > BigInteger.valueOf(Int.MAX_VALUE.toLong())) throw Invalid()
            val frames = divided[0].toInt()
            repeat(count.toInt()) { result.add(FlacIndexedAccessUnit(pts, duration, frame, frames)); pts = Math.addExact(pts, duration); frame = Math.addExact(frame, frames.toLong()) }
        }
        if (result.size != sampleCount) return null
        if (totalSamples != 0L && totalSamples != frame) return null
        val ordinals = HashMap<Long, Int>(result.size * 2)
        result.forEachIndexed { index, unit ->
            val n = BigInteger.valueOf(unit.ptsTicks).multiply(BigInteger.valueOf(1_000_000))
            val parts = n.divideAndRemainder(BigInteger.valueOf(timeScale.toLong()))
            val floor = parts[0].longValueExact()
            if (ordinals.put(floor, index) != null) throw Invalid()
            if (parts[1] != BigInteger.ZERO && ordinals.put(Math.addExact(floor, 1L), index) != null) throw Invalid()
        }
        Table(trackId, timeScale, sampleRate, channels, moov.copyOfRange(dfla.payload, dfla.end), result, ordinals)
        } catch (_: Invalid) { null } catch (_: ArithmeticException) { null } catch (_: IndexOutOfBoundsException) { null }
    }
}
