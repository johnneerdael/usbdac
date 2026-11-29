package dev.usbdac.validator

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class NativeCorpusManifestTest {
    private fun fixture(): Pair<JSONObject, ByteArray> {
        val hash = "a".repeat(64)
        val provenance = JSONObject().put("sha256", JSONObject().put("media.flac", hash).put("ref.pcm", hash)).toString().toByteArray()
        val cases = JSONArray()
        repeat(13) { i -> cases.put(JSONObject().put("case_id", "case$i").put("codec", "FLAC").put("container", "FLAC")
            .put("source_valid_bits", 32).put("producer_storage_bits", 32).put("sample_rate", 44100).put("channels", 2)
            .put("valid_frames", 100).put("media_bytes", 20).put("reference_bytes", 800).put("seek_ms", 1).put("seek_start_frame", 45)
            .put("nominal_tail_frames", 0).put("operations", JSONArray(listOf("full", "seek", "repeat"))).put("pause_applicability", "not_applicable_short")
            .put("media_path", "expanded/media.flac").put("media_sha256", hash).put("reference_path", "expanded/ref.pcm").put("reference_sha256", hash)
            .put("channel_order_evidence", "count-only")) }
        return JSONObject().put("schema_version", 1).put("corpus_id", "essential-native-analytical-2v").put("version", 1)
            .put("provenance_sha256", ReferenceCorpus.sha256(provenance)).put("cases", cases) to provenance
    }
    @Test fun rationalSeekUsesPublicIntegerMilliseconds() {
        val (plan, provenance) = fixture()
        val specs = NativeCorpusManifest.parse(plan.toString().toByteArray(), provenance)
        assertEquals(44100, specs.first().sampleRate)
        val reference = ReferenceCorpus.Case("case", 2, 100, File("unused"), "media", "ref", sampleRate = 44100, seekMs = 1)
        assertEquals(45, reference.expectedSeekFrame())
    }
    @Test fun overflowTraversalAndWrongHashAreRejected() {
        fun invalid(change: (JSONObject) -> Unit) {
            val (plan, provenance) = fixture(); change(plan.getJSONArray("cases").getJSONObject(0))
            try { NativeCorpusManifest.parse(plan.toString().toByteArray(), provenance); fail("expected rejection") } catch (_: Exception) { }
        }
        invalid { it.put("valid_frames", Long.MAX_VALUE) }
        invalid { it.put("media_path", "expanded/../secret") }
        invalid { it.put("media_sha256", "b".repeat(64)) }
        invalid { it.put("seek_ms", Long.MAX_VALUE) }
        invalid { it.put("valid_frames", 1.5) }
    }
    @Test fun schemaAndProvenanceAreBound() {
        val (plan, provenance) = fixture()
        plan.put("schema_version", 2)
        try { NativeCorpusManifest.parse(plan.toString().toByteArray(), provenance); fail("schema") } catch (_: Exception) { }
        val (other, data) = fixture(); other.put("provenance_sha256", "b".repeat(64))
        try { NativeCorpusManifest.parse(other.toString().toByteArray(), data); fail("provenance") } catch (_: Exception) { }
    }
}
