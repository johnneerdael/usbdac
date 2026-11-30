package dev.usbdac.validator

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class FileFormatJournalTest {
    private val run = "test-run"
    private val plan = "1".repeat(64)
    private fun digest(text: String) = ReferenceCorpus.sha256(text.toByteArray(Charsets.UTF_8))
    private fun record(seq: Int, previous: String, id: String, type: String, phase: String): String {
        val payload = JSONObject().put("planned_phase_id", phase).put("status", "passed_software")
        val body = JSONObject().put("schema", 1).put("run_id", run).put("plan_sha256", plan).put("seq", seq)
            .put("previous_record_sha256", previous).put("record_id", id).put("type", type)
            .put("payload_sha256", digest(payload.toString())).put("payload", payload).toString()
        return body.dropLast(1) + ",\"record_sha256\":\"${digest(body)}\"}"
    }
    private fun replay(text: String): FileFormatJournal.Replay {
        val file = File.createTempFile("validator-journal", ".jsonl")
        return try { file.writeText(text); FileFormatJournal.replay(file, run, plan) } finally { file.delete() }
    }
    @Test fun completeTerminalAndIdenticalDuplicateRemainOneAward() {
        val start = record(1, "0".repeat(64), "start", "phase_started", "case/software")
        val hash = JSONObject(start).getString("record_sha256")
        val terminal = record(2, hash, "terminal", "phase_terminal", "case/software")
        val result = replay("$start\n$terminal\n$terminal\n")
        assertFalse(result.corrupt); assertFalse(result.tornTail); assertEquals(2, result.records.size)
    }
    @Test fun truncatedTerminalDoesNotAwardAndInteriorConflictStopsReplay() {
        val start = record(1, "0".repeat(64), "start", "phase_started", "case/software")
        val hash = JSONObject(start).getString("record_sha256")
        val terminal = record(2, hash, "terminal", "phase_terminal", "case/software")
        val torn = replay("$start\n${terminal.dropLast(5)}")
        assertTrue(torn.tornTail); assertFalse(torn.corrupt); assertEquals(1, torn.records.size)
        val conflicting = terminal.replace("passed_software", "failed")
        val corrupt = replay("$start\n$terminal\n$conflicting\n")
        assertTrue(corrupt.corrupt); assertEquals(2, corrupt.records.size)
    }
    @Test fun foreignPlanAndTerminalWithoutStartAreCorrupt() {
        val terminal = record(1, "0".repeat(64), "terminal", "phase_terminal", "case/software")
        assertTrue(replay("$terminal\n").corrupt)
        val start = record(1, "0".repeat(64), "start", "phase_started", "case/software")
        assertTrue(replay(start.replace(plan, "2".repeat(64)) + "\n").corrupt)
    }
}
