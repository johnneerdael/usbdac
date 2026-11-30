package dev.usbdac.validator

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class FileFormatStoreIdentityTest {
    @Test fun reopeningRejectsChangedWavManifestAndAllowsOlderPlanWithoutHash() {
        val directory = Files.createTempDirectory("file-format-store").toFile()
        try {
            val corpus = "canonical-wav-manifest".toByteArray()
            val plan = JSONObject().put("schema_version", 1).put("suite", "file_formats").put("run_id", "test")
                .put("corpus_sha256", ReferenceCorpus.sha256(corpus))
            directory.resolve("file-format-plan.json").writeText(plan.toString())
            directory.resolve("file-format-corpus.json").writeBytes(corpus)
            assertNotNull(FileFormatStore.open(directory))
            directory.resolve("file-format-corpus.json").writeText("changed")
            try { FileFormatStore.open(directory); fail("changed corpus must fail") } catch (_: IllegalArgumentException) { }
            plan.remove("corpus_sha256"); directory.resolve("file-format-plan.json").writeText(plan.toString())
            assertNotNull(FileFormatStore.open(directory))
        } finally { directory.deleteRecursively() }
    }
    @Test fun reopeningBindsExactRedactedWavPackManifestBytes() {
        val directory = Files.createTempDirectory("wavpack-store").toFile()
        try {
            val manifest = "{\"corpus_id\":\"wavpack-test\"}".toByteArray()
            val plan = JSONObject().put("schema_version", 1).put("suite", "file_formats").put("run_id", "wv-test")
                .put("wavpack_manifest_sha256", ReferenceCorpus.sha256(manifest))
            directory.resolve("file-format-plan.json").writeText(plan.toString())
            directory.resolve("wavpack-case-manifest.json").writeBytes(manifest)
            assertNotNull(FileFormatStore.open(directory))
            directory.resolve("wavpack-case-manifest.json").writeText("{}")
            try { FileFormatStore.open(directory); fail("changed WavPack manifest must fail") } catch (_: IllegalArgumentException) { }
            plan.remove("wavpack_manifest_sha256"); directory.resolve("file-format-plan.json").writeText(plan.toString())
            assertNotNull(FileFormatStore.open(directory))
        } finally { directory.deleteRecursively() }
    }

}
