package dev.usbdac.validator

import android.content.Context
import org.json.JSONObject
import java.io.File

/** Imports verified, build-mapped original references without copying provenance paths. */
internal object WavPackCorpus {
    const val SOURCE_MANIFEST = "1a7b9388c629d25d533e3eda69cc1905468f24b566ef8bfcad62e5b17336a611"
    private val stems = listOf("i16", "i24", "i32", "f32")
    data class Imported(val manifest: ByteArray, val cases: List<ReferenceCorpus.Case>, val assets: Map<String, File>, val hashes: Map<String, String>, val stockProbe: File)

    fun load(context: Context, destination: File): Imported {
        val raw = context.assets.open("wavpack-corpus/verified-assets.json").use { ReferenceCorpus.readBounded(it, 256 * 1024) }
        val json = JSONObject(raw.toString(Charsets.UTF_8))
        require(json.getInt("schema_version") == 1 && json.getString("corpus_id") == "wavpack-5.9.0-corrected-host-v1")
        require(json.getString("source_manifest_sha256") == SOURCE_MANIFEST && json.getString("license").startsWith("CC0"))
        val table = json.getJSONObject("files")
        val names = stems.flatMap { stem -> listOf("$stem-pure.wv", "$stem.wv", "$stem.wvc", "$stem.s32",
            "$stem-alternate.wvc", "$stem-alternate.s32", "$stem-alternate.wv", "$stem-truncated-first.wvc", "$stem-truncated-last.wvc", "$stem-late-corrupt.wvc") }
        require(table.length() == names.size && names.toSet().size == names.size)
        val assets = names.associateWith { name ->
            require(name.matches(Regex("[a-z0-9.-]+")))
            val entry = table.getJSONObject(name); val bytes = entry.getLong("bytes")
            val hash = entry.getString("sha256"); require(bytes in 1..(1024 * 1024L) && hash.matches(Regex("[0-9a-f]{64}")))
            val content = context.assets.open("wavpack-corpus/$name").use { ReferenceCorpus.readBounded(it, Math.toIntExact(bytes)) }
            require(content.size.toLong() == bytes && ReferenceCorpus.sha256(content) == hash) { "WavPack asset identity mismatch: $name" }
            File(destination, "wv-$name").also { it.writeBytes(content) }
        }
        fun hash(name: String) = table.getJSONObject(name).getString("sha256")
        val cases = stems.flatMap { stem ->
            val bits = if (stem == "f32") 32 else stem.drop(1).toInt()
            val kind = if (stem == "f32") ReferenceCorpus.NumericKind.IEEE_FLOAT32 else ReferenceCorpus.NumericKind.SIGNED_MSB_INT32
            val ref = assets.getValue("$stem.s32").readBytes(); require(ref.size == 4096 * 2 * 4)
            listOf(false, true).map { corrected ->
                val mediaName = if (corrected) "$stem.wv" else "$stem-pure.wv"
                ReferenceCorpus.Case("wv-$stem-${if (corrected) "corrected" else "pure"}", 2, 4096,
                    assets.getValue(mediaName), hash(mediaName), hash("$stem.s32"), sampleRate = 48000,
                    sourceValidBits = bits, codec = "WavPack", container = "WAVPACK", expectedPcm = ref,
                    seekMs = 40, pauseApplicable = false, channelOrderEvidence = "wavpack_channel_identities",
                    numericKind = kind, fidelity = if (corrected) "hybrid_corrected" else "pure_lossless",
                    wavPackAssociation = if (corrected) ReferenceCorpus.WavPackAssociation(assets.getValue("$stem.wvc"), hash("$stem.wvc"), "wavpack-$stem-pair-v1") else null)
            }
        }
        val alternate = ReferenceCorpus.Case("wv-i16-alternate-corrected", 2, 4096, assets.getValue("i16-alternate.wv"),
            hash("i16-alternate.wv"), hash("i16-alternate.s32"), sampleRate = 48000, sourceValidBits = 16,
            codec = "WavPack", container = "WAVPACK", expectedPcm = assets.getValue("i16-alternate.s32").readBytes(),
            seekMs = 40, pauseApplicable = false, channelOrderEvidence = "wavpack_channel_identities", fidelity = "hybrid_corrected",
            wavPackAssociation = ReferenceCorpus.WavPackAssociation(assets.getValue("i16-alternate.wvc"), hash("i16-alternate.wvc"), "wavpack-i16-alternate-pair-v1"))
        val stock = context.assets.open("wavpack-corpus/stock-probe.mp3").use { ReferenceCorpus.readBounded(it, 1024 * 1024) }
        require(ReferenceCorpus.sha256(stock) == "ba7118d0806960fa7b24a8be0688f829e32f1ac94e5e44d8428dd7fdeb40be8d")
        val stockFile = File(destination, "wavpack-mixed-stock-probe.mp3").also { it.writeBytes(stock) }
        return Imported(raw, cases + alternate, assets, names.associateWith(::hash), stockFile)
    }
}
