package dev.usbdac.formats.essential

import dev.usbdac.media3.NativePcmNumericKind
import dev.usbdac.sourceio.OwnedLocalInputLease
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayDeque

/** Bounded modern APE descriptor/seek-table admission on the original file lease. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class ApeRegistration : NativeAudioBackendRegistration, NativeHostBackendRegistration {
    override val id = "ffmpeg-ape"
    override fun recognizes(prefix: ByteArray) = prefix.size >= 4 && String(prefix, 0, 4, Charsets.US_ASCII) == "MAC "
    override fun requiredPrefixBytes(prefix: ByteArray): Int {
        if (!recognizes(prefix)) return prefix.size
        if (prefix.size < 52) return maxOf(prefix.size, 52)
        val b = ByteBuffer.wrap(prefix).order(ByteOrder.LITTLE_ENDIAN)
        val version = b.getShort(4).toInt() and 65535
        if (version !in 3980..3990) throw NativeBackendFailure("profile_unqualified", false)
        fun u32(at: Int) = b.getInt(at).toLong() and 0xffffffffL
        val descriptor = u32(8); val header = u32(12); val table = u32(16); val wave = u32(20)
        val audio = u32(24); val high = u32(28); val tail = u32(32)
        val headerEnd = try { Math.addExact(descriptor, header) } catch (_: ArithmeticException) { throw NativeFormatException("APE metadata arithmetic") }
        if (descriptor !in 52..1048576 || header !in 24..1048576 || headerEnd > 1048576 || wave > 1048576 || high != 0L || tail != 0L || audio == 0L)
            throw NativeBackendFailure("profile_unqualified", false)
        if (prefix.size.toLong() < headerEnd) return maxOf(prefix.size, headerEnd.toInt())
        val h = ByteBuffer.wrap(prefix).order(ByteOrder.LITTLE_ENDIAN); val p = descriptor.toInt()
        val compression = h.getShort(p).toInt() and 65535; val blocks = h.getInt(p + 4).toLong() and 0xffffffffL
        val last = h.getInt(p + 8).toLong() and 0xffffffffL; val count = h.getInt(p + 12).toLong() and 0xffffffffL
        val bits = h.getShort(p + 16).toInt() and 65535; val channels = h.getShort(p + 18).toInt() and 65535; val rate = h.getInt(p + 20)
        if (compression !in setOf(1000, 2000, 3000, 4000, 5000) || channels !in 1..2 || bits !in setOf(8, 16, 24) || rate !in 1..384000 ||
            count !in 1..131072 || blocks == 0L || last == 0L || last > blocks || table != count * 4 ||
            blocks * channels * 4 + 8 + ((blocks + 4607) / 4608) * 16 > 4L * 1024 * 1024) throw NativeBackendFailure("profile_unqualified", false)
        val required = try { Math.addExact(headerEnd, Math.addExact(table, wave)) } catch (_: ArithmeticException) { throw NativeFormatException("APE metadata arithmetic") }
        if (required > 1048576) throw NativeBackendFailure("resource_limit", false)
        return maxOf(prefix.size, required.toInt())
    }
    override fun prepareHost(request: NativeHostBackendRequest): PreparedNativeAudioInput {
        val prefix = request.prefix(); val length = request.input.size()
        val cursor = ContainerHeaderCursor(if (length >= 0) length else Long.MAX_VALUE, { pos, dst, off, count ->
            if (pos < 0 || pos > prefix.size || count.toLong() > prefix.size - pos) -1 else { prefix.copyInto(dst, off, pos.toInt(), pos.toInt() + count); count }
        }, { if (request.input.isCancelled()) throw IOException("APE admission cancelled") }, { android.os.SystemClock.elapsedRealtime() }, android.os.SystemClock.elapsedRealtime() + 2000)
        val plan = ApeHeaderScan.inspect(cursor)
        if (plan.dataStart != prefix.size.toLong()) throw NativeBackendFailure("profile_unqualified", false)
        return ApeSequentialInput(request.input, prefix, plan)
    }
    override fun inspect(request: NativeBackendRequest): NativeBackendInspection {
        val prepared = prepare(request)
        return object : NativeBackendInspection {
            private var value: PreparedNativeAudioInput? = prepared
            override fun commit() = checkNotNull(value).also { value = null }
            override fun close() { value?.close(); value = null }
        }
    }
    override fun prepare(request: NativeBackendRequest): PreparedNativeAudioInput {
        val owner = request.input; val receipt = owner.resourceReceipt(); val now = { android.os.SystemClock.elapsedRealtime() }; val deadline = now() + 2000
        fun active() {
            if (request.cancelled() || owner.isCancelled()) throw IOException("APE admission cancelled")
            owner.validateIdentity(); if (owner.resourceReceipt() != receipt) throw SourceChangedException("APE owner changed")
        }
        val cursor = ContainerHeaderCursor(owner.grantedLength(), owner::readAt, ::active, now, deadline)
        val plan = ApeHeaderScan.inspect(cursor)
        cursor.verifyRawEvidence(deadline, admission = true); active()
        return ApeInput(owner, plan.positions, plan.sizes, plan.skips, plan.extra, plan.channels, plan.bits, plan.rate, plan.total, plan.groupSamples, request.cancelled) { active(); cursor.verifyRawEvidence(); active() }
    }
}

internal data class ApePlan(val positions: LongArray, val sizes: IntArray, val skips: IntArray, val extra: ByteArray,
    val channels: Int, val bits: Int, val rate: Int, val total: Long, val groupSamples: Int, val dataStart: Long, val dataEnd: Long)

internal object ApeHeaderScan {
    fun inspect(cursor: ContainerHeaderCursor): ApePlan {
        val raw = cursor.read(0, 52); val b = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        if (b.int != 0x2043414d) throw NativeFormatException("APE signature")
        val version = b.short.toInt() and 65535; b.short
        if (version !in 3980..3990) throw NativeBackendFailure("profile_unqualified", false)
        fun u32() = b.int.toLong() and 0xffffffffL
        val descSize = u32(); val headerSize = u32(); val tableSize = u32(); val waveHeader = u32()
        val audioLow = u32(); val audioHigh = u32(); val waveTail = u32()
        if (descSize !in 52..1048576 || headerSize !in 24..1048576 || waveHeader > 1048576 || waveTail != 0L || audioHigh != 0L)
            throw NativeBackendFailure("profile_unqualified", false)
        if (descSize > 52) cursor.read(52, (descSize - 52).toInt())
        val header = cursor.read(descSize, headerSize.toInt()); val h = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        val compression = h.short.toInt() and 65535; val flags = h.short.toInt() and 65535
        val blocks = h.int.toLong() and 0xffffffffL; val last = h.int.toLong() and 0xffffffffL; val count = h.int.toLong() and 0xffffffffL
        val bits = h.short.toInt() and 65535; val channels = h.short.toInt() and 65535; val rate = h.int
        if (compression !in setOf(1000, 2000, 3000, 4000, 5000) || channels !in 1..2 || bits !in setOf(8, 16, 24) || rate !in 1..384000 ||
            count !in 1..131072 || blocks == 0L || last == 0L || last > blocks ||
            blocks * channels * 4 + 8 + ((blocks + 4607) / 4608) * 16 > 4L * 1024 * 1024 || tableSize != count * 4)
            throw NativeBackendFailure("profile_unqualified", false)
        val tableOffset = Math.addExact(descSize, headerSize); val table = cursor.read(tableOffset, tableSize.toInt())
        if (waveHeader > 0) cursor.read(Math.addExact(tableOffset, tableSize), waveHeader.toInt())
        val first = Math.addExact(Math.addExact(tableOffset, tableSize), waveHeader); val end = Math.addExact(first, audioLow)
        if (audioLow == 0L || audioLow % 4 != 0L || end > cursor.length) throw NativeFormatException("APE audio extent")
        val positions = LongArray(count.toInt()); val sizes = IntArray(count.toInt()); val skips = IntArray(count.toInt())
        val entries = ByteBuffer.wrap(table).order(ByteOrder.LITTLE_ENDIAN)
        for (i in positions.indices) { val pos = entries.int.toLong() and 0xffffffffL; if ((i == 0 && pos != first) || pos < first || pos >= end || (i > 0 && pos <= positions[i - 1])) throw NativeFormatException("APE seek table"); positions[i] = pos }
        for (i in positions.indices) {
            val skip = ((positions[i] - first) and 3).toInt(); val next = if (i + 1 < positions.size) positions[i + 1] else end
            val size = Math.addExact(next - positions[i], skip.toLong()).let { (it + 3) and -4L }
            if (size <= 0 || size > 8L * 1024 * 1024 - 8 || positions[i] - skip < first || size > end - (positions[i] - skip)) throw NativeFormatException("APE frame extent")
            positions[i] -= skip; sizes[i] = size.toInt(); skips[i] = skip
        }
        val total = Math.addExact(Math.multiplyExact(count - 1, blocks), last)
        val extra = ByteBuffer.allocate(6).order(ByteOrder.LITTLE_ENDIAN).putShort(version.toShort()).putShort(compression.toShort()).putShort(flags.toShort()).array()
        return ApePlan(positions, sizes, skips, extra, channels, bits, rate, total, blocks.toInt(), first, end)
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class ApeInput(private val owner: OwnedLocalInputLease, private val positions: LongArray, private val sizes: IntArray, private val skips: IntArray,
    extra: ByteArray, private val channels: Int, private val bits: Int, private val rate: Int, private val total: Long, private val groupSamples: Int,
    private val cancelledByHost: () -> Boolean, private val verifyHeaders: () -> Unit) : PreparedNativeAudioInput, dev.usbdac.player.PlaybackRetirementRegistryConsumer {
    private val contexts = NativeContextScope()
    override fun bindPlaybackRetirement(registry: dev.usbdac.player.PlaybackRetirementRegistry) = contexts.bindPlaybackRetirement(registry)
    private val extra = extra.copyOf(); private val receipt = owner.resourceReceipt()
    override val descriptor = NativeBackendDescriptor("ffmpeg-ape", "Monkey's Audio", "audio/ape", rate, channels, bits, total,
        NativePcmNumericKind.SIGNED_MSB_INT32, null, false, "lossless_integer", "ape_channel_order", 0, (1..channels).toList(),
        origin = "APE", sourcePrecisionBits = bits, engineVersion = "FFmpeg 9.1", seekMethod = "INDEXED_FRAME", requiresActivation = true)
    @Volatile private var cancelled = false
    private var decoder: NativeDecoder? = null; private var epoch = 0L; private var index = 0; private var target = 0L; private var emitted = 0L
    private var drained = false; private val decoded = ArrayDeque<DecodedFrame>(); private var frameOffset = 0; private var currentGroupStart = 0L; private var currentGroupFrames = 0
    private fun active() { if (cancelled || cancelledByHost() || owner.isCancelled()) throw IOException("APE source cancelled"); owner.validateIdentity(); if (owner.resourceReceipt() != receipt) throw SourceChangedException("APE owner changed") }
    override fun activate() {
        active(); check(decoder == null); val codec = NativeDecoder.codecId("ape")
        val wire = ByteBuffer.allocate(80 + extra.size).order(ByteOrder.LITTLE_ENDIAN).put("UFG2".toByteArray()).putInt(codec).putInt(rate).putInt(channels)
            .putInt(bits).putInt(1).putInt(rate).putLong(total).putInt(extra.size).putInt(1).putInt(0).putInt(bits).putInt(-99).putInt(0x20455041)
            .putInt(0).putInt(0).putLong(0).putInt(0).put(extra).array()
        decoder = NativeDecoder.create(wire, contexts.registry)
    }
    override fun retireDecoder() { decoder?.close(); decoder = null; decoded.clear(); frameOffset = 0 }
    override fun reprepare() { index = 0; target = 0; emitted = 0; drained = false; activate() }
    override fun cancel() { cancelled = true }
    override fun close() = retireDecoder()
    override fun seek(targetFrame: Long, nextEpoch: Long): NativeSeekResult {
        if (targetFrame !in 0..total || nextEpoch < 0) throw IOException("APE seek range")
        retireDecoder(); active(); verifyHeaders(); active(); epoch = nextEpoch; target = targetFrame; emitted = targetFrame; drained = false
        index = if (targetFrame == total) positions.size else (targetFrame / groupSamples).toInt()
        if (targetFrame < total) { activate(); decodeGroup(); if (decoded.isEmpty()) throw IOException("APE seek did not decode") }
        return NativeSeekResult(epoch, targetFrame, targetFrame == total, "INDEXED_FRAME")
    }
    private fun decodeGroup() {
        active(); if (index >= positions.size) return
        val idx = index; val raw = ByteArray(sizes[idx]); var done = 0
        while (done < raw.size) { active(); val n = owner.readAt(positions[idx] + done, raw, done, raw.size - done); active(); if (n <= 0 || n > raw.size - done) throw IOException("APE packet truncated"); done += n }
        val start = idx.toLong() * groupSamples; val count = minOf(groupSamples.toLong(), total - start).toInt()
        val payload = ByteBuffer.allocate(raw.size + 8).order(ByteOrder.LITTLE_ENDIAN).putInt(count).putInt(skips[idx]).put(raw).array()
        val packet = ByteBuffer.allocate(payload.size + 32).order(ByteOrder.LITTLE_ENDIAN).put("UFP1".toByteArray())
            .putLong(start).putLong(start).putLong(count.toLong()).putInt(payload.size).put(payload).array()
        val output = parseDecodedBlocks(checkNotNull(decoder).decode(packet), channels); active()
        var emittedByGroup = 0L
        for (part in output) {
            val expected = start + emittedByGroup
            if (part.pts != Long.MIN_VALUE && part.pts != start && part.pts != expected) throw IOException("APE frame timestamp")
            emittedByGroup = Math.addExact(emittedByGroup, part.frames.toLong()); if (emittedByGroup > count) throw IOException("APE decoded group exceeds source")
        }
        if (emittedByGroup != count.toLong()) throw IOException("APE coding group incomplete")
        currentGroupStart = start; currentGroupFrames = count
        var pts = start
        output.forEach { part -> decoded.add(DecodedFrame(pts, part.frames, part.pcm)); pts += part.frames }
        index++
    }
    override fun next(): NativeNormalizedBlock? {
        active()
        while (true) {
            if (emitted == total) {
                if (!drained && decoder != null) { drained = true; if (parseDecodedBlocks(checkNotNull(decoder).decode(null), channels).isNotEmpty()) throw IOException("APE unexpected delayed output") }
                return null
            }
            if (decoded.isEmpty()) { if (index >= positions.size) throw IOException("APE premature end"); decodeGroup() }
            val part = decoded.first(); val end = part.pts + part.frames; val first = maxOf(part.pts + frameOffset, target)
            if (first >= end) { decoded.removeFirst(); frameOffset = 0; continue }
            if (first != emitted) throw IOException("APE sample discontinuity")
            val skip = (first - part.pts).toInt(); val count = minOf(part.frames - skip, 65536 / (channels * 4))
            val data = part.pcm.duplicate().apply { position(skip * channels * 4); limit((skip + count) * channels * 4) }
            val bytes = ByteArray(data.remaining()).also(data::get); emitted += count; frameOffset = skip + count
            if (frameOffset == part.frames) { decoded.removeFirst(); frameOffset = 0 }
            return NativeNormalizedBlock(epoch, first, count, NativePcmNumericKind.SIGNED_MSB_INT32, bytes, channels,
                NativeSpanProof.VerifiedCodingGroup(currentGroupStart, currentGroupFrames))
        }
    }
}

/** APE sequential source with a four-byte overlap window; never reopens the host. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class ApeSequentialInput(private val host: NativeHostInput, prefix: ByteArray, private val plan: ApePlan) : PreparedNativeAudioInput, dev.usbdac.player.PlaybackRetirementRegistryConsumer {
    private val contexts = NativeContextScope(); override fun bindPlaybackRetirement(registry: dev.usbdac.player.PlaybackRetirementRegistry) = contexts.bindPlaybackRetirement(registry)
    private val original = prefix.copyOf()
    override val descriptor = NativeBackendDescriptor("ffmpeg-ape", "Monkey's Audio", "audio/ape", plan.rate, plan.channels, plan.bits, plan.total,
        NativePcmNumericKind.SIGNED_MSB_INT32, null, false, "lossless_integer", "ape_channel_order", 0, (1..plan.channels).toList(),
        origin = "APE", sourcePrecisionBits = plan.bits, engineVersion = "FFmpeg 9.1", seekMethod = "UNAVAILABLE", requiresActivation = true)
    @Volatile private var cancelled = false
    private var decoder: NativeDecoder? = null; private var index = 0; private var position = plan.dataStart; private var carry = ByteArray(0)
    private var emitted = 0L; private val decoded = ArrayDeque<DecodedFrame>(); private var frameOffset = 0
    private var groupStart = 0L; private var groupFrames = 0; private var drained = false
    private fun active() { if (cancelled || host.isCancelled()) throw IOException("APE stream cancelled") }
    private fun readFully(bytes: ByteArray, start: Int = 0) {
        var at = start
        while (at < bytes.size) { active(); val n = host.read(bytes, at, bytes.size - at); active(); if (n <= 0 || n > bytes.size - at) throw IOException("APE stream truncated"); at += n; position += n }
    }
    override fun activate() {
        active(); check(decoder == null)
        val actual = ByteArray(original.size); var read = 0
        while (read < actual.size) { val n = host.read(actual, read, actual.size - read); active(); if (n <= 0 || n > actual.size - read) throw IOException("APE prefix truncated"); read += n }
        if (!actual.contentEquals(original)) throw SourceChangedException("APE source prefix changed")
        val codec = NativeDecoder.codecId("ape")
        val wire = ByteBuffer.allocate(80 + plan.extra.size).order(ByteOrder.LITTLE_ENDIAN).put("UFG2".toByteArray()).putInt(codec).putInt(plan.rate).putInt(plan.channels)
            .putInt(plan.bits).putInt(1).putInt(plan.rate).putLong(plan.total).putInt(plan.extra.size).putInt(1).putInt(0).putInt(plan.bits).putInt(-99).putInt(0x20455041)
            .putInt(0).putInt(0).putLong(0).putInt(0).put(plan.extra).array()
        decoder = NativeDecoder.create(wire, contexts.registry)
    }
    override fun retireDecoder() { decoder?.close(); decoder = null; decoded.clear(); carry = ByteArray(0) }
    override fun reprepare() { throw IOException("APE one-pass source cannot rewind") }
    override fun cancel() { cancelled = true }
    override fun close() = retireDecoder()
    override fun seek(targetFrame: Long, nextEpoch: Long): NativeSeekResult = throw IOException("APE sequential seek unavailable")
    private fun decodeGroup() {
        active(); if (index >= plan.sizes.size) return
        val idx = index; val start = plan.positions[idx]; val size = plan.sizes[idx]
        if (start > position || position - start > carry.size || start + size < position) throw IOException("APE sequential overlap")
        val overlap = (position - start).toInt(); val raw = ByteArray(size)
        if (overlap > 0) carry.copyInto(raw, 0, carry.size - overlap, carry.size)
        readFully(raw, overlap)
        carry = raw.copyOfRange(maxOf(0, raw.size - 4), raw.size)
        val first = idx.toLong() * plan.groupSamples; val count = minOf(plan.groupSamples.toLong(), plan.total - first).toInt()
        val payload = ByteBuffer.allocate(raw.size + 8).order(ByteOrder.LITTLE_ENDIAN).putInt(count).putInt(plan.skips[idx]).put(raw).array()
        val packet = ByteBuffer.allocate(payload.size + 32).order(ByteOrder.LITTLE_ENDIAN).put("UFP1".toByteArray())
            .putLong(first).putLong(first).putLong(count.toLong()).putInt(payload.size).put(payload).array()
        val output = parseDecodedBlocks(checkNotNull(decoder).decode(packet), plan.channels); active()
        var total = 0L
        for (part in output) {
            val expected = first + total
            if (part.pts != Long.MIN_VALUE && part.pts != first && part.pts != expected) throw IOException("APE stream timestamp")
            total = Math.addExact(total, part.frames.toLong()); if (total > count) throw IOException("APE stream group exceeds source")
        }
        if (total != count.toLong()) throw IOException("APE stream group incomplete")
        groupStart = first; groupFrames = count; var pts = first
        output.forEach { part -> decoded.add(DecodedFrame(pts, part.frames, part.pcm)); pts += part.frames }
        index++
    }
    override fun next(): NativeNormalizedBlock? {
        active()
        while (true) {
            if (emitted == plan.total) {
                if (!drained && decoder != null) { drained = true; if (parseDecodedBlocks(checkNotNull(decoder).decode(null), plan.channels).isNotEmpty()) throw IOException("APE delayed output") }
                return null
            }
            if (decoded.isEmpty()) { if (index >= plan.sizes.size) throw IOException("APE stream ended early"); decodeGroup() }
            val frame = decoded.first(); if (frame.pts + frameOffset != emitted) throw IOException("APE stream discontinuity")
            val count = minOf(frame.frames - frameOffset, 65536 / (plan.channels * 4))
            val buffer = frame.pcm.duplicate().apply { position(frameOffset * plan.channels * 4); limit((frameOffset + count) * plan.channels * 4) }
            val bytes = ByteArray(buffer.remaining()).also(buffer::get); val first = emitted
            emitted += count; frameOffset += count; if (frameOffset == frame.frames) { decoded.removeFirst(); frameOffset = 0 }
            return NativeNormalizedBlock(0, first, count, NativePcmNumericKind.SIGNED_MSB_INT32, bytes, plan.channels,
                NativeSpanProof.VerifiedCodingGroup(groupStart, groupFrames))
        }
    }
}
