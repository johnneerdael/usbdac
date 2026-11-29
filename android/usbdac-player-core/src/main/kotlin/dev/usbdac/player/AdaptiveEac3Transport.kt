package dev.usbdac.player

import java.io.ByteArrayOutputStream
import java.io.IOException

/** Bounded passive MPEG-TS evidence parser. It never selects a track or authorizes an AU. */
internal class AdaptiveEac3Transport {
    data class Program(val number: Int, val pmtPid: Int)
    data class Elementary(val program: Int, val pid: Int, val streamType: Int, val descriptors: ByteArray)
    data class Pes(val pid: Int, val pts33: Long?, val bytes: ByteArray)
    data class Tables(val pat: ByteArray, val pmt: ByteArray, val program: Program, val elementary: List<Elementary>)
    private data class Continuity(val counter: Int, val packet: ByteArray)
    private val continuity = HashMap<Int, Continuity>()
    private val pendingDiscontinuity = HashSet<Int>()
    private val psi = HashMap<Int, SectionAssembler>()
    private val programs = LinkedHashMap<Int, Program>()
    private val patSections = TableAssembler()
    private val pmtSections = HashMap<Int, TableAssembler>()
    private val tables = LinkedHashMap<Int, Tables>()
    private val pes = HashMap<Int, ByteArrayOutputStream>()
    private val output = ArrayList<Pes>()
    private var outputBytes = 0
    private val tail = ByteArrayOutputStream(188)
    private var patBytes: ByteArray? = null
    private var failed: String? = null
    private var completed = false
    fun failure(): String? = failed
    fun tables(): List<Tables> = tables.values.toList()
    fun drainPes(): List<Pes> = output.toList().also { output.clear(); outputBytes = 0 }
    private fun fail(reason: String): Nothing { failed = reason; throw IOException(reason) }

    /** Feed exactly the next bytes returned by the selected source, including partial packets. */
    fun accept(bytes: ByteArray) {
        failed?.let { throw IOException(it) }
        if (completed) fail("eac3_ts_after_eos")
        var at = 0
        while (at < bytes.size) {
            val n = minOf(188 - tail.size(), bytes.size - at)
            tail.write(bytes, at, n); at += n
            if (tail.size() == 188) { val packet = tail.toByteArray(); tail.reset(); packet(packet) }
        }
    }
    /** A segment or PES end is not source EOS; call only for actual elementary/source EOS. */
    fun finish() {
        failed?.let { throw IOException(it) }
        if (completed || tail.size() != 0 || psi.values.any { it.pending() }) fail("eac3_ts_terminal_unqualified")
        for ((pid, data) in pes) if (data.size() != 0) closePes(pid, data)
        completed = true
    }
    private fun packet(p: ByteArray) {
        if (p[0] != 0x47.toByte()) fail("eac3_ts_sync")
        val b1 = p[1].toInt() and 255; val b3 = p[3].toInt() and 255
        val start = b1 and 0x40 != 0
        val pid = ((b1 and 31) shl 8) or (p[2].toInt() and 255)
        val relevant = pid == 0 || programs.values.any { it.pmtPid == pid } ||
            tables.values.any { table -> table.elementary.any { it.pid == pid } }
        if (!relevant) return
        if (b1 and 0x80 != 0 || b3 and 0xc0 != 0) fail("eac3_ts_transport_or_scrambling")
        val control = (b3 ushr 4) and 3; val counter = b3 and 15
        if (control == 0) fail("eac3_ts_adaptation")
        var offset = 4; var discontinuity = false
        if (control and 2 != 0) {
            val length = p[offset].toInt() and 255; offset++
            if (length > 188 - offset) fail("eac3_ts_adaptation")
            if (length > 0) discontinuity = p[offset].toInt() and 0x80 != 0
            offset += length
        }
        val hasPayload = control and 1 != 0
        if (!hasPayload) {
            if (discontinuity) {
                if ((pes[pid]?.size() ?: 0) != 0 || psi[pid]?.pending() == true) fail("eac3_ts_discontinuity_in_group")
                pendingDiscontinuity.add(pid)
            }
            return
        }
        discontinuity = discontinuity || pendingDiscontinuity.remove(pid)
        if (discontinuity && psi[pid]?.pending() == true) fail("eac3_ts_discontinuity_in_group")
        if (offset >= 188) fail("eac3_ts_payload")
        val prior = continuity[pid]
        if (prior != null && !discontinuity) {
            if (counter == prior.counter) {
                if (p.contentEquals(prior.packet)) return
                fail("eac3_ts_conflicting_retransmission")
            }
            if (counter != ((prior.counter + 1) and 15)) fail("eac3_ts_continuity")
        }
        if (discontinuity && (pes[pid]?.size() ?: 0) != 0) fail("eac3_ts_discontinuity_in_group")
        continuity[pid] = Continuity(counter, p.copyOf())
        if (pid == 0 || programs.values.any { it.pmtPid == pid }) {
            val assembler = psi.getOrPut(pid) { SectionAssembler() }
            assembler.feed(p, offset, start) { section -> if (pid == 0) parsePat(section) else parsePmt(pid, section) }
        } else if (tables.values.any { table -> table.elementary.any { it.pid == pid } }) {
            val sink = pes.getOrPut(pid) { ByteArrayOutputStream() }
            if (start && sink.size() != 0) closePes(pid, sink)
            if (!start && sink.size() == 0) fail("eac3_ts_pes_start_missing")
            if (188 - offset > 1024 * 1024 - sink.size() ||
                pes.values.sumOf { it.size().toLong() } + (188 - offset) > 2L * 1024 * 1024) fail("eac3_ts_pes_bounds")
            sink.write(p, offset, 188 - offset)
        }
    }
    private inner class SectionAssembler {
        private val data = ByteArrayOutputStream()
        private var required = -1
        fun pending() = data.size() != 0
        fun feed(packet: ByteArray, offset: Int, start: Boolean, emit: (ByteArray) -> Unit) {
            var at = offset
            if (start) {
                if (at >= 188) fail("eac3_ts_psi_pointer")
                val pointer = packet[at++].toInt() and 255
                if (pointer > 188 - at) fail("eac3_ts_psi_pointer")
                if (data.size() > 0) {
                    val end = at + pointer
                    while (at < end && data.size() > 0) push(packet[at++], emit)
                    if (data.size() != 0) fail("eac3_ts_psi_gap")
                    while (at < end) { if (packet[at++].toInt() and 255 != 0xff) fail("eac3_ts_psi_pointer") }
                } else {
                    repeat(pointer) { if (packet[at++].toInt() and 255 != 0xff) fail("eac3_ts_psi_unexplained_prefix") }
                }
            } else if (data.size() == 0) return
            while (at < 188) {
                if (data.size() == 0 && packet[at].toInt() and 255 == 0xff) return
                push(packet[at++], emit)
            }
        }
        private fun push(value: Byte, emit: (ByteArray) -> Unit) {
            if (data.size() >= 4096) fail("eac3_ts_psi_bounds")
            data.write(value.toInt() and 255)
            if (data.size() == 3) {
                val raw = data.toByteArray(); required = 3 + (((raw[1].toInt() and 15) shl 8) or (raw[2].toInt() and 255))
                if (required !in 8..4096) fail("eac3_ts_psi_bounds")
            }
            if (required == data.size()) {
                val section = data.toByteArray(); data.reset(); required = -1
                if (crc(section) != 0) fail("eac3_ts_psi_crc")
                emit(section)
            }
        }
    }
    private fun crc(bytes: ByteArray): Int {
        var crc = -1
        bytes.forEach { byte ->
            crc = crc xor ((byte.toInt() and 255) shl 24)
            repeat(8) { crc = if (crc and Int.MIN_VALUE != 0) (crc shl 1) xor 0x04c11db7 else crc shl 1 }
        }
        return crc
    }
    private inner class TableAssembler {
        private var version = -1
        private var identity = -1
        private var last = -1
        private var complete = false
        private val sections = LinkedHashMap<Int, ByteArray>()
        fun accept(section: ByteArray): List<ByteArray>? {
            if (section.size < 8 || section[5].toInt() and 1 == 0) fail("eac3_ts_table_not_current")
            val key = u16(section, 3); val nextVersion = (section[5].toInt() ushr 1) and 31
            val number = section[6].toInt() and 255; val nextLast = section[7].toInt() and 255
            if (number > nextLast) fail("eac3_ts_table_section")
            if (version != nextVersion || identity != key || last != nextLast) {
                if (version >= 0) fail(if (complete) "eac3_ts_table_epoch_changed" else "eac3_ts_table_changed_incomplete")
                sections.clear(); version = nextVersion; identity = key; last = nextLast; complete = false
            }
            val old = sections[number]
            if (old != null && !old.contentEquals(section)) fail("eac3_ts_conflicting_section")
            sections[number] = section.copyOf()
            if (sections.values.sumOf { it.size.toLong() } > 2L * 1024 * 1024) fail("eac3_ts_psi_bounds")
            if (sections.size != last + 1) return null
            val result = (0..last).map { sections[it] ?: return null }
            complete = true
            return result
        }
    }
    private fun u16(b: ByteArray, at: Int) = ((b[at].toInt() and 255) shl 8) or (b[at+1].toInt() and 255)
    private fun parsePat(section: ByteArray) {
        if (section.size < 12 || section[0].toInt() != 0 || section[1].toInt() and 0x80 == 0 || (section.size - 12) % 4 != 0)
            fail("eac3_ts_pat_unqualified")
        val complete = patSections.accept(section) ?: return
        val next = LinkedHashMap<Int, Program>()
        for (part in complete) {
            var at = 8
            while (at < part.size - 4) {
                val number = u16(part, at); val pid = u16(part, at+2) and 0x1fff; at += 4
                if (number != 0 && (pid == 0 || next.put(number, Program(number, pid)) != null)) fail("eac3_ts_pat_unqualified")
            }
        }
        if (next.isEmpty() || next.size > 64) fail("eac3_ts_pat_unqualified")
        val original = complete.fold(ByteArrayOutputStream()) { out, value -> out.apply { write(value) } }.toByteArray()
        if (patBytes != null && !original.contentEquals(patBytes)) {
            if (pes.values.any { it.size() != 0 }) fail("eac3_ts_pat_changed_in_group")
            tables.clear(); psi.keys.retainAll(setOf(0)); pmtSections.clear(); pes.clear()
        }
        patBytes = original; programs.clear(); programs.putAll(next)
    }
    private fun parsePmt(pid: Int, section: ByteArray) {
        if (section.size < 16 || section[0].toInt() != 2 || section[1].toInt() and 0x80 == 0) fail("eac3_ts_pmt_unqualified")
        val program = programs[u16(section, 3)]?.takeIf { it.pmtPid == pid } ?: fail("eac3_ts_pmt_program")
        val complete = pmtSections.getOrPut(pid) { TableAssembler() }.accept(section) ?: return
        val streams = ArrayList<Elementary>(); val seen = HashSet<Int>()
        for (part in complete) {
            var at = 12 + (u16(part, 10) and 0x0fff)
            if (at > part.size - 4) fail("eac3_ts_pmt_bounds")
            while (at < part.size - 4) {
                if (part.size - 4 - at < 5) fail("eac3_ts_pmt_bounds")
                val type = part[at].toInt() and 255; val elementaryPid = u16(part, at+1) and 0x1fff
                val size = u16(part, at+3) and 0x0fff; at += 5
                if (size > part.size - 4 - at || !seen.add(elementaryPid)) fail("eac3_ts_pmt_bounds")
                val descriptor = part.copyOfRange(at, at+size); at += size
                var pos = 0; var enhanced = type == 0x87
                while (pos < descriptor.size) {
                    if (descriptor.size - pos < 2) fail("eac3_ts_descriptor")
                    val tag = descriptor[pos].toInt() and 255; val length = descriptor[pos+1].toInt() and 255; pos += 2
                    if (length > descriptor.size - pos) fail("eac3_ts_descriptor")
                    if (tag == 0x7a || tag == 5 && length >= 4 && String(descriptor, pos, 4, Charsets.ISO_8859_1) == "EAC3") enhanced = true
                    pos += length
                }
                if (enhanced && (type == 0x87 || type == 6)) streams.add(Elementary(program.number, elementaryPid, type, descriptor))
            }
        }
        val originalPat = patBytes ?: fail("eac3_ts_pat_missing")
        val originalPmt = complete.fold(ByteArrayOutputStream()) { out, value -> out.apply { write(value) } }.toByteArray()
        val old = tables[program.number]
        if (old != null && !old.pmt.contentEquals(originalPmt) && pes.values.any { it.size() != 0 }) fail("eac3_ts_pmt_changed_in_group")
        tables[program.number] = Tables(originalPat.copyOf(), originalPmt, program, streams)
    }
    private fun closePes(pid: Int, data: ByteArrayOutputStream) {
        val value = data.toByteArray(); data.reset()
        if (value.size < 9 || value[0].toInt() != 0 || value[1].toInt() != 0 || value[2].toInt() and 255 != 1) fail("eac3_ts_pes_header")
        val streamId = value[3].toInt() and 255
        if (streamId != 0xbd && streamId !in 0xc0..0xdf) fail("eac3_ts_pes_stream_id")
        val length = u16(value, 4)
        if (length != 0 && value.size != length + 6) fail("eac3_ts_pes_extent")
        if (value[6].toInt() and 0xc0 != 0x80 || value[6].toInt() and 0x30 != 0) fail("eac3_ts_pes_header")
        val flags = (value[7].toInt() ushr 6) and 3; val header = value[8].toInt() and 255
        if (9 + header > value.size || flags == 1 || (flags != 0 && header < 5) || (flags == 3 && header < 10)) fail("eac3_ts_pes_header")
        if (flags == 3 && ((value[14].toInt() ushr 4) and 15 != 1 || value[14].toInt() and 1 == 0 ||
                value[16].toInt() and 1 == 0 || value[18].toInt() and 1 == 0)) fail("eac3_ts_dts")
        val pts = if (flags == 0) null else {
            val a = value[9].toInt() and 255; val b = value[10].toInt() and 255; val c = value[11].toInt() and 255
            val d = value[12].toInt() and 255; val e = value[13].toInt() and 255
            if (a and 1 == 0 || c and 1 == 0 || e and 1 == 0 || a ushr 4 != (if (flags == 2) 2 else 3)) fail("eac3_ts_pts")
            ((a.toLong() and 14) shl 29) or (b.toLong() shl 22) or ((c.toLong() and 254) shl 14) or (d.toLong() shl 7) or (e.toLong() ushr 1)
        }
        val payloadSize = value.size - 9 - header
        if (output.size >= 8192 || payloadSize > 2 * 1024 * 1024 - outputBytes) fail("eac3_ts_pes_bounds")
        output.add(Pes(pid, pts, value.copyOfRange(9+header, value.size))); outputBytes += payloadSize
    }
}
