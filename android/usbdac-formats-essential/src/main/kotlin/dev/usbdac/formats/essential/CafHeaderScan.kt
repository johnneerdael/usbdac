package dev.usbdac.formats.essential

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

/** Header-only CAF scan. It does not inspect, cache, or skip by reading encoded packets. */
internal object CafHeaderScan {
    data class Result(val decision: ContainerAdmission.Decision, val media: LongRange? = null,
        val unknownSizeField: Long? = null, val packetSizes: IntArray? = null, val format: HeaderFormatEvidence? = null,
        val packetPositions: LongArray? = null, val packetTimestamps: LongArray? = null, val unknownRawSize: ByteArray? = null)

    private class MalformedCaf(message: String) : IOException(message)

    fun inspect(cursor: ContainerHeaderCursor): Result {
        fun bytes(at: Long, n: Int) = cursor.read(at, n)
        fun word(b: ByteArray, at: Int) = String(b, at, 4, Charsets.US_ASCII)
        fun be(b: ByteArray) = ByteBuffer.wrap(b).order(ByteOrder.BIG_ENDIAN)
        var tentative: ContainerAdmission.Decision? = null
        try {
            val header = bytes(0, 8)
            if (word(header, 0) != "caff") return Result(ContainerAdmission.Decision.Stock("Not CAF"))
            if (!header.copyOfRange(4, 8).contentEquals(byteArrayOf(0, 1, 0, 0))) return Result(ContainerAdmission.Decision.Unqualified("Unsupported CAF version or flags"))
            var at = 8L; val found = mutableSetOf<String>(); var desc: ByteArray? = null; var cookie: ByteArray? = null
            var table: ByteArray? = null; var channelLayout: ByteArray? = null; var media: LongRange? = null; var unknownField: Long? = null; var unknownRawSize: ByteArray? = null
            fun mark(next: ContainerAdmission.Decision) {
                fun rank(d: ContainerAdmission.Decision?): Int = when (d) {
                    is ContainerAdmission.Decision.Protected -> 3
                    is ContainerAdmission.Decision.Corrupt -> 2
                    is ContainerAdmission.Decision.Unqualified -> 1
                    else -> 0
                }
                if (rank(next) > rank(tentative)) tentative = next
            }
            while (at < cursor.length) {
                cursor.node(0)
                if (cursor.length - at < 12) throw MalformedCaf("Truncated CAF chunk")
                val h = bytes(at, 12); val kind = word(h, 0); val declared = be(h).getLong(4)
                val payload = at + 12
                if (declared < -1 || (declared == -1L && kind != "data")) throw MalformedCaf("Invalid CAF chunk size")
                val size = if (declared == -1L) cursor.length - payload else declared
                if (size < 0 || size > cursor.length - payload) throw MalformedCaf("CAF chunk exceeds source")
                val end = payload + size
                if (kind in setOf("encr", "drms", "sinf")) mark(ContainerAdmission.Decision.Protected("CAF protection chunk $kind"))
                if (desc == null && kind != "desc") throw MalformedCaf("CAF description must be first")
                if (kind in setOf("desc", "kuki", "pakt", "data") && !found.add(kind)) throw MalformedCaf("Duplicate CAF chunk")
                when (kind) {
                    "encr", "drms", "sinf" -> mark(ContainerAdmission.Decision.Protected("CAF protection chunk $kind"))
                    "desc", "kuki", "pakt", "info", "chan" -> {
                        if (size > 4L * 1024 * 1024 || size > Int.MAX_VALUE) throw ContainerHeaderCursor.Limit("CAF metadata limit")
                        val content = bytes(payload, size.toInt())
                        when (kind) {
                            "desc" -> desc = content
                            "kuki" -> cookie = content
                            "pakt" -> table = content
                            "chan" -> { if (channelLayout != null) throw MalformedCaf("Duplicate CAF channel layout"); channelLayout = content }
                            "info" -> {
                                if (content.size < 4) throw MalformedCaf("Invalid CAF info")
                                val entries = be(content).int.toLong() and 0xffffffffL
                                if (entries > 4096) throw ContainerHeaderCursor.Limit("CAF info limit")
                                var index = 4
                                repeat(entries.toInt()) {
                                    fun text(): String {
                                        val start = index
                                        while (index < content.size && content[index] != 0.toByte()) { cursor.consumeWork(1); index++ }
                                        if (index == content.size) throw MalformedCaf("Unterminated CAF info")
                                        return String(content, start, index++ - start, Charsets.UTF_8)
                                    }
                                    val key = text().lowercase(Locale.ROOT); text()
                                    if (key == "drm" || key.startsWith("drm-") || key.startsWith("drm_") || key.startsWith("drm:") || key.startsWith("encryption"))
                                        mark(ContainerAdmission.Decision.Protected("CAF protection metadata"))
                                }
                                if (index != content.size) mark(ContainerAdmission.Decision.Unqualified("Extra CAF info bytes"))
                            }
                        }
                    }
                    "data" -> {
                        if (size < 4) throw MalformedCaf("CAF data lacks edit counter")
                        bytes(payload, 4)
                        if (size == 4L) throw MalformedCaf("Empty CAF audio")
                        media = (payload + 4)..(end - 1)
                        if (declared == -1L) {
                            if (cookie == null || table == null) mark(ContainerAdmission.Decision.Unqualified("Unknown-size data precedes required metadata"))
                            unknownField = at + 4
                            unknownRawSize = h.copyOfRange(4, 12)
                        }
                    }
                    "free" -> Unit
                    "uuid" -> mark(ContainerAdmission.Decision.Unqualified("Unknown CAF UUID"))
                    else -> mark(ContainerAdmission.Decision.Unqualified("Unknown CAF chunk $kind"))
                }
                at = end
            }
            val d = desc ?: throw MalformedCaf("Missing CAF description")
            if (d.size != 32) throw MalformedCaf("Invalid CAF description")
            if (word(d, 8) != "alac") return Result(tentative ?: ContainerAdmission.Decision.Stock("CAF is not ALAC"))
            if (!found.containsAll(setOf("desc", "kuki", "pakt", "data"))) throw MalformedCaf("CAF missing required chunk")
            tentative?.let { return Result(it) }
            val description = be(d); val rate = description.getDouble(0); val frames = description.getInt(20).toLong() and 0xffffffffL
            val channels = description.getInt(24); val declaredBits = description.getInt(28)
            val flags = description.getInt(12); val bytesPerPacket = description.getInt(16)
            val c = cookie!!
            val base = when {
                c.size == 24 -> 0
                c.size == 36 && be(c).getInt(0) == 36 && word(c, 4) == "alac" && be(c).getInt(8) == 0 -> 12
                c.size == 48 && be(c).getInt(0) == 12 && word(c, 4) == "frma" && word(c, 8) == "alac" &&
                    be(c).getInt(12) == 36 && word(c, 16) == "alac" && be(c).getInt(20) == 0 -> 24
                else -> throw MalformedCaf("Invalid ALAC cookie")
            }
            if (c[base + 4] != 0.toByte()) throw MalformedCaf("Invalid ALAC cookie version")
            val cookieFrames = be(c).getInt(base).toLong() and 0xffffffffL
            val bits = c[base + 5].toInt() and 255; val cookieChannels = c[base + 9].toInt() and 255
            val cookieRate = be(c).getInt(base + 20).toLong() and 0xffffffffL
            val flagBits = when (flags) { 1 -> 16; 2 -> 20; 3 -> 24; 4 -> 32; else -> 0 }
            if (rate != cookieRate.toDouble() || channels != cookieChannels || (declaredBits != 0 && declaredBits != bits) || (flags != 0 && flagBits != bits) || bytesPerPacket != 0 || frames != cookieFrames ||
                frames !in 1..Int.MAX_VALUE.toLong() || cookieRate !in 1..384000 || !NativeRegistry.accepts(NativeCodec.ALAC, bits, channels) ||
                frames > 1048576L / channels)
                return Result(ContainerAdmission.Decision.Unqualified("CAF ALAC descriptor not qualified"))
            channelLayout?.let {
                if (it.size != 12 || be(it).getInt(4) != 0 || be(it).getInt(8) != 0 ||
                    be(it).getInt(0) != (if (channels == 1) 0x00640001 else 0x00650002))
                    return Result(ContainerAdmission.Decision.Unqualified("CAF channel layout not qualified"))
            }
            val t = table!!; if (t.size < 24) throw MalformedCaf("Truncated CAF pakt")
            val tb = be(t); val count = tb.long; val valid = tb.long; val priming = tb.int.toLong() and 0xffffffffL; val remainder = tb.int.toLong() and 0xffffffffL
            // Pinned AVIndexEntry is asserted as 24 bytes in JNI. av_fast_realloc's
            // N*24 + floor(N*24/16) + 32 is <= 3,342,368 at this cap; even
            // transient old+new allocations fit within the 8 MiB index budget.
            if (count !in 1..131072 || valid <= 0 || priming != 0L || remainder >= frames || remainder > Int.MAX_VALUE)
                return Result(ContainerAdmission.Decision.Unqualified("CAF trim or index bounds"))
            val nominal = Math.multiplyExact(count, frames)
            if (Math.addExact(valid, remainder) != nominal) return Result(ContainerAdmission.Decision.Unqualified("CAF ambiguous valid interval"))
            val packetSizes = IntArray(count.toInt()); var sum = 0L
            for (i in packetSizes.indices) {
                cursor.consumeWork(1); var value = 0; var ended = false
                for (j in 0..3) {
                    if (!tb.hasRemaining()) throw MalformedCaf("Truncated CAF packet table")
                    val b = tb.get().toInt() and 255; value = (value shl 7) or (b and 127)
                    if (b and 128 == 0) { ended = true; break }
                }
                if (!ended || value <= 0) throw MalformedCaf("Invalid CAF packet size")
                if (value > 8 * 1024 * 1024) return Result(ContainerAdmission.Decision.Unqualified("CAF packet exceeds native bound"))
                packetSizes[i] = value; sum = Math.addExact(sum, value.toLong())
            }
            val extent = media!!
            if (sum != extent.last - extent.first + 1) throw MalformedCaf("CAF packet spans do not cover data")
            val positions = LongArray(packetSizes.size); val timestamps = LongArray(packetSizes.size); var offset = extent.first
            for (i in packetSizes.indices) {
                cursor.consumeWork(1); positions[i] = offset; timestamps[i] = Math.multiplyExact(i.toLong(), frames)
                offset = Math.addExact(offset, packetSizes[i].toLong())
            }
            val normalizedCookie = ByteArray(36).also {
                ByteBuffer.wrap(it).order(ByteOrder.BIG_ENDIAN).putInt(36).put("alac".toByteArray(Charsets.US_ASCII)).putInt(0)
                c.copyInto(it, 12, base, base + 24)
            }
            return Result(ContainerAdmission.Decision.Native(NativeCandidate(NativeContainer.CAF, NativeCodec.ALAC,
                CafTrim(count, valid, remainder.toInt(), frames.toInt()))), extent, unknownField, packetSizes,
                HeaderFormatEvidence(cookieRate.toInt(), channels, bits, valid, normalizedCookie), positions, timestamps, unknownRawSize)
        } catch (e: ContainerHeaderCursor.Limit) { return Result(tentative ?: ContainerAdmission.Decision.Unqualified(e.message ?: "CAF limit")) }
        catch (e: ArithmeticException) { return Result(if (tentative is ContainerAdmission.Decision.Protected) tentative!! else ContainerAdmission.Decision.Corrupt("CAF arithmetic overflow")) }
        catch (e: MalformedCaf) { return Result(if (tentative is ContainerAdmission.Decision.Protected) tentative!! else ContainerAdmission.Decision.Corrupt(e.message ?: "Malformed CAF")) }
    }
}
