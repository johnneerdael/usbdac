package dev.usbdac.validator

import org.json.JSONObject
import java.math.BigDecimal
import java.math.BigInteger

/** Immutable, bounded case plan parsed before any native Player or output is constructed. */
internal object NativeCorpusManifest {
    data class Spec(val id: String, val mediaPath: String, val mediaSha256: String, val mediaBytes: Long,
        val referencePath: String, val referenceSha256: String, val referenceBytes: Long,
        val codec: String, val container: String, val sampleRate: Int, val channels: Int, val validBits: Int,
        val validFrames: Int, val tailFrames: Long, val seekMs: Long, val operations: Set<String>, val channelEvidence: String)
    private fun integer(value: Any): Long = when (value) {
        is Int -> value.toLong(); is Long -> value; is BigInteger -> value.longValueExact(); is BigDecimal -> value.longValueExact()
        else -> throw IllegalArgumentException("Expected an integral JSON number")
    }
    private fun JSONObject.longExact(name: String) = integer(get(name))
    fun parse(manifest: ByteArray, provenance: ByteArray): List<Spec> {
        require(manifest.size in 1..(256 * 1024) && provenance.size in 1..(256 * 1024))
        val plan = JSONObject(manifest.toString(Charsets.UTF_8))
        require(plan.longExact("schema_version") == 1L && plan.getString("corpus_id") == "essential-native-analytical-2v" && plan.longExact("version") == 1L)
        require(ReferenceCorpus.sha256(provenance) == plan.getString("provenance_sha256"))
        val hashes = JSONObject(provenance.toString(Charsets.UTF_8)).getJSONObject("sha256")
        val entries = plan.getJSONArray("cases"); require(entries.length() == 13)
        val seen = mutableSetOf<String>()
        return (0 until entries.length()).map { index ->
            val e = entries.getJSONObject(index); val id = e.getString("case_id")
            require(id.matches(Regex("[a-z0-9-]+")) && seen.add(id))
            val codec = e.getString("codec"); val container = e.getString("container")
            require((codec == "FLAC" && container == "FLAC") || (codec == "ALAC" && container in setOf("MOV", "CAF")))
            val bits = Math.toIntExact(e.longExact("source_valid_bits")); require(bits in if (codec == "FLAC") setOf(8, 12, 16, 20, 24, 32) else setOf(16, 24, 32))
            val rate = e.longExact("sample_rate"); val channels = e.longExact("channels"); val frames = e.longExact("valid_frames")
            require(rate in 1L..384000L && channels in 1L..2L && frames in 1L..(1024 * 1024L) && e.longExact("producer_storage_bits") == 32L)
            val referenceBytes = e.longExact("reference_bytes"); val mediaBytes = e.longExact("media_bytes")
            require(mediaBytes in 1L..(1024 * 1024L) && referenceBytes in 1L..(1024 * 1024L))
            require(Math.multiplyExact(Math.multiplyExact(frames, channels), 4L) == referenceBytes)
            val seekMs = e.longExact("seek_ms"); require(seekMs >= 0)
            val seekFrame = Math.addExact(Math.multiplyExact(seekMs, rate), 999) / 1000
            require(seekFrame <= frames && seekFrame == e.longExact("seek_start_frame"))
            val tail = e.longExact("nominal_tail_frames"); require(tail >= 0 && (container == "CAF" || tail == 0L))
            val operationsArray = e.getJSONArray("operations"); val ops = (0 until operationsArray.length()).map { operationsArray.getString(it) }.toSet()
            require(ops.size == operationsArray.length() && ops == setOf("full", "seek", "repeat") && e.getString("pause_applicability") == "not_applicable_short")
            fun checkedAsset(pathName: String, hashName: String): Pair<String, String> {
                val path = e.getString(pathName); val hash = e.getString(hashName)
                require(path.matches(Regex("(?:expanded|special)/[a-z0-9.-]+")) && hash.matches(Regex("[0-9a-f]{64}")))
                if (path.startsWith("expanded/")) require(hashes.getString(path.substringAfter('/')) == hash)
                return path to hash
            }
            val media = checkedAsset("media_path", "media_sha256"); val reference = checkedAsset("reference_path", "reference_sha256")
            Spec(id, media.first, media.second, mediaBytes, reference.first, reference.second, referenceBytes,
                codec, container, Math.toIntExact(rate), Math.toIntExact(channels), bits, Math.toIntExact(frames), tail,
                seekMs, ops, e.getString("channel_order_evidence"))
        }
    }
}
