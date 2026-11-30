package dev.usbdac.validator

import android.system.Os
import android.system.OsConstants
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

/** Serialized authority for phase facts. A terminal is visible only after append and fsync. */
internal class FileFormatJournal(private val directory: File, private val runId: String, private val planHash: String, private val plannedPhases: Set<String>? = null) {
    private val file = File(directory, "file-format-events.jsonl")
    private var sequence = 0L
    private var previous = "0".repeat(64)
    private val starts = mutableSetOf<String>()
    private val terminals = mutableSetOf<String>()
    private val records = mutableSetOf<String>()
    private var runTerminal = false
    data class Replay(val records: List<JSONObject>, val validBytes: Long, val tornTail: Boolean, val corrupt: Boolean)

    init {
        require(directory.isDirectory && planHash.matches(Regex("[0-9a-f]{64}")))
        if (!file.exists()) {
            FileOutputStream(file).use { it.fd.sync() }
            syncDirectory(directory)
        }
        val replay = replay(file, runId, planHash)
        check(!replay.corrupt && !replay.tornTail) { "Journal requires recovery before append" }
        replay.records.forEach { record ->
            sequence = record.getLong("seq"); previous = record.getString("record_sha256")
            records.add(record.getString("record_id"))
            check(!runTerminal) { "Record after run terminal" }
            if (record.getString("type") == "run_terminal") runTerminal = true
            val phase = record.getJSONObject("payload").optString("planned_phase_id")
            if (record.getString("type") in setOf("phase_started", "phase_terminal", "phase_recovery")) check(plannedPhases == null || phase in plannedPhases) { "Unplanned phase" }
            when (record.getString("type")) {
                "phase_started" -> check(starts.add(phase))
                "phase_terminal" -> check(phase in starts && terminals.add(phase))
                "phase_recovery" -> check(terminals.add(phase))
            }
        }
    }
    @Synchronized fun append(type: String, id: String, payload: JSONObject): JSONObject {
        require(!runTerminal && id.isNotBlank() && id !in records)
        val phase = payload.optString("planned_phase_id")
        if (type in setOf("phase_started", "phase_terminal", "phase_recovery")) require(plannedPhases == null || phase in plannedPhases) { "Unplanned phase" }
        when (type) {
            "phase_started" -> require(phase.isNotBlank() && phase !in starts && phase !in terminals)
            "phase_terminal" -> require(phase in starts && phase !in terminals)
            "phase_recovery" -> require(phase.isNotBlank() && phase !in terminals)
        }
        val payloadText = payload.toString()
        val record = JSONObject().put("schema", 1).put("run_id", runId).put("plan_sha256", planHash)
            .put("seq", sequence + 1).put("previous_record_sha256", previous).put("record_id", id)
            .put("type", type).put("payload_sha256", digest(payloadText)).put("payload", JSONObject(payloadText))
        val body = record.toString()
        val hash = digest(body)
        val framed = body.dropLast(1) + ",\"record_sha256\":\"" + hash + "\"}"
        FileOutputStream(file, true).use { stream -> stream.write((framed + "\n").toByteArray(Charsets.UTF_8)); stream.fd.sync() }
        record.put("record_sha256", hash)
        sequence++; previous = record.getString("record_sha256"); records.add(id)
        if (type == "run_terminal") runTerminal = true
        when (type) { "phase_started" -> starts.add(phase); "phase_terminal", "phase_recovery" -> terminals.add(phase) }
        return record
    }
    companion object {
        private fun digest(value: String) = ReferenceCorpus.sha256(value.toByteArray(Charsets.UTF_8))
        fun syncDirectory(directory: File) {
            val fd = Os.open(directory.absolutePath, OsConstants.O_RDONLY, 0)
            try {
                check(OsConstants.S_ISDIR(Os.fstat(fd).st_mode)) { "Sync target is not a directory" }
                Os.fsync(fd)
            } finally { Os.close(fd) }
        }
        fun atomicWrite(file: File, bytes: ByteArray) {
            val temp = File(file.parentFile, file.name + ".tmp")
            FileOutputStream(temp).use { it.write(bytes); it.fd.sync() }
            check(temp.renameTo(file)) { "Cannot publish ${file.name}" }
            syncDirectory(file.parentFile!!)
        }
        fun replay(file: File, runId: String, planHash: String): Replay {
            require(file.length() <= 64L * 1024 * 1024) { "Journal exceeds limit" }
            val bytes = file.readBytes()
            val out = mutableListOf<JSONObject>()
            var offset = 0; var seq = 0L; var previous = "0".repeat(64); var runTerminal = false
            val ids = mutableMapOf<String, String>(); val starts = mutableSetOf<String>(); val terminals = mutableSetOf<String>()
            while (offset < bytes.size) {
                val end = bytes.indexOf('\n'.code.toByte(), offset)
                if (end < 0) return Replay(out, offset.toLong(), true, false)
                if (end - offset > 1024 * 1024) return Replay(out, offset.toLong(), false, true)
                val text = runCatching {
                    Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(bytes, offset, end - offset)).toString()
                }.getOrElse { return Replay(out, offset.toLong(), false, true) }
                val record = runCatching { JSONObject(text) }.getOrNull() ?: return Replay(out, offset.toLong(), end == bytes.lastIndex, end != bytes.lastIndex)
                val existing = runCatching { ids[record.getString("record_id")] }.getOrNull()
                if (existing != null) {
                    if (existing != text) return Replay(out, offset.toLong(), false, true)
                    offset = end + 1
                    continue
                }
                val valid = runCatching {
                    val hash = record.getString("record_sha256")
                    val suffix = ",\"record_sha256\":\"$hash\"}"
                    check(text.endsWith(suffix))
                    val calculated = digest(text.dropLast(suffix.length) + "}")
                    val payload = record.getJSONObject("payload")
                    val id = record.getString("record_id")
                    val type = record.getString("type")
                    check(!runTerminal)
                    if (type == "run_terminal") runTerminal = true
                    val phase = payload.optString("planned_phase_id")
                    check(record.getInt("schema") == 1 && record.getString("run_id") == runId && record.getString("plan_sha256") == planHash)
                    check(record.getLong("seq") == seq + 1 && record.getString("previous_record_sha256") == previous)
                    check(id.isNotBlank() && record.getString("payload_sha256") == digest(payload.toString()) && hash == calculated)
                    ids[id] = text
                    when (type) { "phase_started" -> check(phase.isNotBlank() && phase !in terminals && starts.add(phase)); "phase_terminal" -> check(phase in starts && terminals.add(phase)); "phase_recovery" -> check(phase.isNotBlank() && terminals.add(phase)) }
                    seq++; previous = hash
                }.isSuccess
                if (!valid) return Replay(out, offset.toLong(), false, true)
                out.add(record); offset = end + 1
            }
            return Replay(out, offset.toLong(), false, false)
        }
        private fun ByteArray.indexOf(value: Byte, start: Int): Int {
            for (index in start until size) if (this[index] == value) return index
            return -1
        }
    }
}
