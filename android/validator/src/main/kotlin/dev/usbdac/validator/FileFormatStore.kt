package dev.usbdac.validator

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.io.FileOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** Storage primitives for a frozen file-format plan; materialized results are never authoritative. */
internal class FileFormatStore private constructor(val directory: File, val plan: JSONObject, val planHash: String) {
    private val runId = plan.getString("run_id")
    private val journalFile = File(directory, "file-format-events.jsonl")
    private var journal: FileFormatJournal? = null
    fun writer(): FileFormatJournal = journal ?: FileFormatJournal(directory, runId, planHash,
        plan.getJSONArray("phases").let { phases -> (0 until phases.length()).map { phases.getJSONObject(it).getString("planned_phase_id") }.toSet() })
        .also { journal = it }

    /** Returns the valid prefix only. Never trusts a prior materialization or pending marker. */
    fun materialize(recovering: Boolean = false): JSONObject {
        val replay = FileFormatJournal.replay(journalFile, runId, planHash)
        val phases = linkedMapOf<String, JSONObject>()
        val planned = plan.getJSONArray("phases")
        for (index in 0 until planned.length()) {
            val phase = planned.getJSONObject(index)
            val id = phase.getString("planned_phase_id")
            val pass = phase.getString("pass")
            require(pass in setOf("software", "hardware") && !phases.containsKey(id)) { "Invalid planned phase" }
            phases[id] = JSONObject().put("planned_phase_id", id).put("pass", pass).put("status", if (recovering) "not_run" else "pending")
                .put("reason", if (replay.corrupt) "journal_corrupt" else if (recovering) "interrupted_before_start" else "awaiting_start")
        }
        var anchor: JSONObject? = null
        var unplannedPhase = false
        for (event in replay.records) {
            val type = event.getString("type")
            val payload = event.getJSONObject("payload")
            val id = payload.optString("planned_phase_id")
            if ((type == "phase_started" || type == "phase_terminal" || type == "phase_recovery") && id !in phases) {
                unplannedPhase = true
                break
            }
            when (type) {
                "phase_started" -> phases[id] = JSONObject().put("planned_phase_id", id).put("pass", phases.getValue(id).getString("pass"))
                    .put("status", if (recovering) "interrupted" else "running")
                    .put("reason", if (recovering) "terminal_not_committed" else "phase_active")
                "phase_terminal", "phase_recovery" -> phases[id] = JSONObject(payload.toString()).put("pass", phases.getValue(id).getString("pass"))
            }
            anchor = event
        }
        val results = JSONObject().put("schema_version", 1).put("run_id", runId).put("plan_sha256", planHash)
            .put("last_committed_seq", anchor?.optLong("seq") ?: 0L)
            .put("last_committed_hash", anchor?.optString("record_sha256") ?: "0".repeat(64))
            .put("journal_corrupt", replay.corrupt || unplannedPhase).put("journal_torn_tail", replay.tornTail).put("unplanned_phase", unplannedPhase)
            .put("phases", JSONArray(phases.values.toList()))
        FileFormatJournal.atomicWrite(File(directory, "file-format-results.json"), results.toString().toByteArray(Charsets.UTF_8))
        return results
    }
    /** Preserve and remove only an unterminated final record. Interior corruption is never truncated. */
    fun preserveTornTail(): Boolean {
        val replay = FileFormatJournal.replay(journalFile, runId, planHash)
        if (replay.corrupt || !replay.tornTail) return false
        val bytes = journalFile.readBytes()
        val tail = bytes.copyOfRange(replay.validBytes.toInt(), bytes.size)
        FileFormatJournal.atomicWrite(File(directory, "file-format-torn-tail.bin"), tail)
        RandomAccessFile(journalFile, "rw").use { it.setLength(replay.validBytes); it.fd.sync() }
        return true
    }
    /** Finalize only the trustworthy journal prefix after process death; never start a player. */
    fun recover(): JSONObject {
        val first = FileFormatJournal.replay(journalFile, runId, planHash)
        if (first.corrupt) return materialize(recovering = true)
        val initial = materialize(recovering = true)
        if (initial.getBoolean("journal_corrupt")) return initial
        if (first.tornTail) preserveTornTail()
        var replay = FileFormatJournal.replay(journalFile, runId, planHash)
        if (replay.records.lastOrNull()?.optString("type") == "run_terminal") return materialize(recovering = true)
        val terminalIds = replay.records.filter { it.optString("type") in setOf("phase_terminal", "phase_recovery") }
            .map { it.getJSONObject("payload").getString("planned_phase_id") }.toSet()
        val startedIds = replay.records.filter { it.optString("type") == "phase_started" }
            .map { it.getJSONObject("payload").getString("planned_phase_id") }.toSet()
        val planned = plan.getJSONArray("phases")
        val writer = writer()
        for (index in 0 until planned.length()) {
            val id = planned.getJSONObject(index).getString("planned_phase_id")
            if (id in terminalIds) continue
            val wasStarted = id in startedIds
            writer.append("phase_recovery", "recovery:$id", JSONObject().put("planned_phase_id", id)
                .put("status", if (wasStarted) "interrupted" else "not_run")
                .put("reason", if (wasStarted) "process_stopped_cleanup_unknown" else "interrupted_before_start"))
        }
        writer.append("run_terminal", "recovery:run_terminal", JSONObject().put("reason", "process_stopped"))
        return materialize(recovering = true)
    }
    /** A publication locator is accepted only with matching archive, plan, terminal and every artifact. */
    fun publishedArchive(archiveDirectory: File): File? = runCatching {
        val locatorFile = File(directory, "file-format-publication.json")
        require(locatorFile.length() in 1..4L * 1024 * 1024)
        val locator = JSONObject(locatorFile.readText())
        val name = locator.getString("archive")
        require(name.matches(Regex("archive-[0-9]+-[0-9]+\\.zip")))
        val archive = File(archiveDirectory, name)
        require(archive.isFile && archive.length() in 1..(65L * 1024 * 1024))
        require(archive.inputStream().use { hashStream(it, 65L * 1024 * 1024).second } == locator.getString("archive_sha256"))
        val replay = FileFormatJournal.replay(journalFile, runId, planHash)
        val anchor = replay.records.lastOrNull() ?: return@runCatching null
        require(!replay.corrupt && !replay.tornTail && anchor.getString("type") == "run_terminal")
        require(locator.getLong("journal_seq") == anchor.getLong("seq") && locator.getString("journal_sha256") == anchor.getString("record_sha256"))
        val manifest = ZipFile(archive).use { zip ->
            val entry = zip.getEntry("file-format-archive-manifest.json") ?: return@runCatching null
            require(entry.size in 1..4L * 1024 * 1024)
            JSONObject(zip.getInputStream(entry).use { ReferenceCorpus.readBounded(it, 4 * 1024 * 1024).toString(Charsets.UTF_8) })
        }
        require(manifest.getString("run_id") == runId && manifest.getString("plan_sha256") == planHash &&
            manifest.getLong("journal_seq") == anchor.getLong("seq") && manifest.getString("journal_sha256") == anchor.getString("record_sha256"))
        require(validatePublished(archive, manifest))
        archive
    }.getOrNull()
    /** Export a corrupt journal and its provable prefix without inventing a run terminal. */
    fun publishIncomplete(target: File): File {
        val replay = FileFormatJournal.replay(journalFile, runId, planHash)
        val incomplete = materialize(recovering = true)
        require(incomplete.getBoolean("journal_corrupt")) { "Incomplete export is reserved for journal corruption" }
        val files = directory.walkTopDown().filter { it.isFile && it.name != "file-format-publication.json" && !it.name.endsWith(".tmp") }
            .toList().sortedBy { it.relativeTo(directory).invariantSeparatorsPath }
        require(files.sumOf { it.length() } <= 64L * 1024 * 1024)
        val entries = JSONArray()
        for (file in files) {
            val name = file.relativeTo(directory).invariantSeparatorsPath
            require(!name.startsWith("/") && name.split('/').none { it == ".." } && file.canonicalPath.startsWith(directory.canonicalPath + File.separator))
            val (size, hash) = file.inputStream().use { hashStream(it, 64L * 1024 * 1024) }
            entries.put(JSONObject().put("path", name).put("size", size).put("sha256", hash))
        }
        val manifest = JSONObject().put("schema_version", 1).put("run_id", runId).put("plan_sha256", planHash)
            .put("status", "incomplete_journal_corrupt").put("journal_seq", incomplete.getLong("last_committed_seq"))
            .put("journal_sha256", incomplete.getString("last_committed_hash")).put("artifacts", entries)
        val temporary = File(target.parentFile, target.name + ".tmp")
        require(!target.exists() && !temporary.exists())
        try {
            FileOutputStream(temporary).use { output ->
                val zip = ZipOutputStream(output)
                for (file in files) {
                    zip.putNextEntry(ZipEntry(file.relativeTo(directory).invariantSeparatorsPath))
                    file.inputStream().use { it.copyTo(zip) }; zip.closeEntry()
                }
                zip.putNextEntry(ZipEntry("file-format-archive-manifest.json"))
                zip.write(manifest.toString().toByteArray(Charsets.UTF_8)); zip.closeEntry(); zip.finish(); zip.flush(); output.fd.sync(); zip.close()
            }
            check(temporary.renameTo(target)); FileFormatJournal.syncDirectory(target.parentFile!!)
            check(validatePublished(target, manifest)) { "Incomplete evidence archive validation failed" }
            return target
        } finally { temporary.delete() }
    }
    /** Publish a completed journal snapshot. Prior archives are never replaced. */
    fun publish(target: File): File {
        val replay = FileFormatJournal.replay(journalFile, runId, planHash)
        require(!replay.corrupt && !replay.tornTail)
        val anchor = replay.records.lastOrNull() ?: error("No committed journal")
        require(anchor.getString("type") == "run_terminal") { "Run terminal not committed" }
        val results = materialize(recovering = false)
        require(!results.getBoolean("journal_corrupt"))
        val files = directory.walkTopDown().filter { it.isFile && it.name !in setOf("pending.json", "file-format-publication.json") && !it.name.endsWith(".tmp") }
            .toList().sortedBy { it.relativeTo(directory).invariantSeparatorsPath }
        require(files.any { it.name == "report.html" }) { "File-format report unavailable" }
        require(files.sumOf { it.length() } <= 64L * 1024 * 1024) { "Archive evidence exceeds limit" }
        val entries = JSONArray()
        files.forEach { file ->
            val name = file.relativeTo(directory).invariantSeparatorsPath
            require(!name.startsWith("/") && name.split('/').none { it == ".." } && file.canonicalPath.startsWith(directory.canonicalPath + File.separator))
            val (size, hash) = file.inputStream().use { hashStream(it, 64L * 1024 * 1024) }
            entries.put(JSONObject().put("path", name).put("size", size).put("sha256", hash))
        }
        val manifest = JSONObject().put("schema_version", 1).put("run_id", runId).put("plan_sha256", planHash)
            .put("journal_seq", anchor.getLong("seq")).put("journal_sha256", anchor.getString("record_sha256")).put("artifacts", entries)
        val temporary = File(target.parentFile, target.name + ".tmp")
        require(!target.exists() && !temporary.exists())
        try {
            FileOutputStream(temporary).use { output ->
                val zip = ZipOutputStream(output)
                files.forEach { file ->
                    zip.putNextEntry(ZipEntry(file.relativeTo(directory).invariantSeparatorsPath))
                    file.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
                zip.putNextEntry(ZipEntry("file-format-archive-manifest.json"))
                zip.write(manifest.toString().toByteArray(Charsets.UTF_8)); zip.closeEntry(); zip.finish()
                zip.flush(); output.fd.sync(); zip.close()
            }
            check(temporary.renameTo(target)) { "Archive rename failed" }
            FileFormatJournal.syncDirectory(target.parentFile!!)
            check(validatePublished(target, manifest)) { "Archive verification failed" }
            val locator = JSONObject().put("archive", target.name).put("archive_sha256", target.inputStream().use { hashStream(it, 65L * 1024 * 1024).second })
                .put("journal_seq", anchor.getLong("seq")).put("journal_sha256", anchor.getString("record_sha256"))
            FileFormatJournal.atomicWrite(File(directory, "file-format-publication.json"), locator.toString().toByteArray(Charsets.UTF_8))
            val marker = File(directory, "pending.json")
            if (marker.exists()) { check(marker.delete()) { "Cannot delete pending marker" }; FileFormatJournal.syncDirectory(directory) }
            return target
        } finally { temporary.delete() }
    }
    private fun validatePublished(archive: File, expected: JSONObject): Boolean = runCatching {
        ZipFile(archive).use { zip ->
            val entry = zip.getEntry("file-format-archive-manifest.json") ?: return@runCatching false
            require(entry.size in 1..4L * 1024 * 1024)
            val manifest = JSONObject(zip.getInputStream(entry).use { ReferenceCorpus.readBounded(it, 4 * 1024 * 1024).toString(Charsets.UTF_8) })
            require(manifest.toString() == expected.toString())
            val artifacts = manifest.getJSONArray("artifacts")
            val names = mutableSetOf("file-format-archive-manifest.json")
            for (index in 0 until artifacts.length()) {
                val item = artifacts.getJSONObject(index)
                val name = item.getString("path")
                require(!name.startsWith("/") && name.split('/').none { it == ".." } && names.add(name))
                val zipEntry = zip.getEntry(name) ?: return@runCatching false
                require(zipEntry.size == item.getLong("size") && zipEntry.size <= 64L * 1024 * 1024)
                val (size, hash) = zip.getInputStream(zipEntry).use { hashStream(it, zipEntry.size) }
                require(size == zipEntry.size && hash == item.getString("sha256"))
            }
            val allNames = zip.entries().asSequence().map { it.name }.toList()
            require(allNames.size == names.size && allNames.toSet() == names)
            true
        }
    }.getOrDefault(false)
    private fun hashStream(input: InputStream, limit: Long): Pair<Long, String> {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            total += count
            require(total <= limit) { "Evidence exceeds its bounded size" }
            digest.update(buffer, 0, count)
        }
        return total to digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }
    companion object {
        fun create(directory: File, plan: JSONObject, corpusManifest: ByteArray, nativeManifest: ByteArray? = null,
            nativeProvenance: ByteArray? = null, wrongReference: ByteArray? = null, protectedInput: ByteArray? = null,
            wavPackManifest: ByteArray? = null, openMptManifest: ByteArray? = null, openMptLedger: ByteArray? = null,
            openMptSourceLedger: ByteArray? = null): FileFormatStore {
            val existed = directory.isDirectory
            require(existed || directory.mkdirs())
            if (!existed) FileFormatJournal.syncDirectory(directory.parentFile!!)
            require(plan.getInt("schema_version") == 1 && plan.getString("suite") == "file_formats")
            if (plan.has("corpus_sha256")) require(plan.getString("corpus_sha256") == ReferenceCorpus.sha256(corpusManifest))
            if (nativeManifest != null || nativeProvenance != null || wrongReference != null || protectedInput != null) {
                require(nativeManifest != null && nativeProvenance != null && wrongReference != null && protectedInput != null &&
                    plan.getString("native_manifest_sha256") == ReferenceCorpus.sha256(nativeManifest) &&
                    plan.getString("native_provenance_sha256") == ReferenceCorpus.sha256(nativeProvenance) &&
                    plan.getJSONObject("wrong_reference").getString("sha256") == ReferenceCorpus.sha256(wrongReference) &&
                    plan.getJSONObject("protected_negative").getString("sha256") == ReferenceCorpus.sha256(protectedInput))
                FileFormatJournal.atomicWrite(File(directory, "native-case-manifest.json"), nativeManifest)
                FileFormatJournal.atomicWrite(File(directory, "native-provenance.json"), nativeProvenance)
                FileFormatJournal.atomicWrite(File(directory, "wrong-reference.pcm"), wrongReference)
                FileFormatJournal.atomicWrite(File(directory, "protected-marker.media"), protectedInput)
            }
            if (wavPackManifest != null || plan.has("wavpack_manifest_sha256")) {
                require(wavPackManifest != null && wavPackManifest.size in 1..(256 * 1024) &&
                    plan.getString("wavpack_manifest_sha256") == ReferenceCorpus.sha256(wavPackManifest))
                FileFormatJournal.atomicWrite(File(directory, "wavpack-case-manifest.json"), wavPackManifest)
            }
            if (openMptManifest != null || openMptLedger != null || openMptSourceLedger != null || plan.has("openmpt_manifest_sha256")) {
                require(openMptManifest != null && openMptLedger != null && openMptSourceLedger != null && openMptManifest.size in 1..(256*1024) && openMptLedger.size in 1..(256*1024) && openMptSourceLedger.size in 1..(256*1024) &&
                    plan.getString("openmpt_manifest_sha256") == ReferenceCorpus.sha256(openMptManifest) &&
                    plan.getString("openmpt_ordinary_ledger_sha256") == ReferenceCorpus.sha256(openMptLedger) &&
                    plan.getString("openmpt_source_ledger_sha256") == ReferenceCorpus.sha256(openMptSourceLedger))
                FileFormatJournal.atomicWrite(File(directory, "openmpt-case-manifest.json"), openMptManifest)
                FileFormatJournal.atomicWrite(File(directory, "openmpt-ordinary-ledger.json"), openMptLedger)
                FileFormatJournal.atomicWrite(File(directory, "openmpt-source-ledger.json"), openMptSourceLedger)
            }
            val bytes = plan.toString().toByteArray(Charsets.UTF_8)
            val hash = ReferenceCorpus.sha256(bytes)
            FileFormatJournal.atomicWrite(File(directory, "file-format-plan.json"), bytes)
            FileFormatJournal.atomicWrite(File(directory, "file-format-corpus.json"), corpusManifest)
            FileFormatJournal.atomicWrite(File(directory, "pending.json"), JSONObject().put("suite", "file_formats")
                .put("run_id", plan.getString("run_id")).put("plan_sha256", hash).toString().toByteArray(Charsets.UTF_8))
            return FileFormatStore(directory, JSONObject(plan.toString()), hash).also { it.writer() }
        }
        fun open(directory: File): FileFormatStore {
            val file = File(directory, "file-format-plan.json")
            require(file.length() in 1..4L * 1024 * 1024)
            val bytes = file.readBytes()
            val plan = JSONObject(bytes.toString(Charsets.UTF_8))
            require(plan.getInt("schema_version") == 1 && plan.getString("suite") == "file_formats")
            if (plan.has("corpus_sha256")) {
                val corpus = File(directory, "file-format-corpus.json")
                require(corpus.length() in 1..(4L * 1024 * 1024) && ReferenceCorpus.sha256(corpus.readBytes()) == plan.getString("corpus_sha256"))
            }
            if (plan.has("native_manifest_sha256")) {
                val nativeManifest = File(directory, "native-case-manifest.json"); val nativeProvenance = File(directory, "native-provenance.json")
                require(nativeManifest.length() in 1..(256 * 1024L) && nativeProvenance.length() in 1..(256 * 1024L))
                require(ReferenceCorpus.sha256(nativeManifest.readBytes()) == plan.getString("native_manifest_sha256") &&
                    ReferenceCorpus.sha256(nativeProvenance.readBytes()) == plan.getString("native_provenance_sha256"))
                val wrongReference = File(directory, "wrong-reference.pcm")
                require(wrongReference.length() in 1..(1024 * 1024L) &&
                    ReferenceCorpus.sha256(wrongReference.readBytes()) == plan.getJSONObject("wrong_reference").getString("sha256"))
                val protectedInput = File(directory, "protected-marker.media")
                require(protectedInput.length() in 1..(1024 * 1024L) &&
                    ReferenceCorpus.sha256(protectedInput.readBytes()) == plan.getJSONObject("protected_negative").getString("sha256"))
            }
            if (plan.has("wavpack_manifest_sha256")) {
                val wavPackManifest = File(directory, "wavpack-case-manifest.json")
                require(wavPackManifest.length() in 1..(256 * 1024L) &&
                    ReferenceCorpus.sha256(wavPackManifest.readBytes()) == plan.getString("wavpack_manifest_sha256"))
            }
            if (plan.has("openmpt_manifest_sha256")) {
                val manifest = File(directory, "openmpt-case-manifest.json"); val ledger = File(directory, "openmpt-ordinary-ledger.json"); val sourceLedger = File(directory, "openmpt-source-ledger.json")
                require(manifest.length() in 1..(256*1024L) && ledger.length() in 1..(256*1024L) && sourceLedger.length() in 1..(256*1024L) &&
                    ReferenceCorpus.sha256(manifest.readBytes()) == plan.getString("openmpt_manifest_sha256") &&
                    ReferenceCorpus.sha256(ledger.readBytes()) == plan.getString("openmpt_ordinary_ledger_sha256") &&
                    ReferenceCorpus.sha256(sourceLedger.readBytes()) == plan.getString("openmpt_source_ledger_sha256"))
            }
            return FileFormatStore(directory, plan, ReferenceCorpus.sha256(bytes))
        }
    }
}
