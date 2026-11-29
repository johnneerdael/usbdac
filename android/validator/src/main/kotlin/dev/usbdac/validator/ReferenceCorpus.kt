package dev.usbdac.validator

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

/** The original WAV32 corpus plus checksum-verified canonical native analytical vectors. */
internal object ReferenceCorpus {
    private const val ROOT = "file-format-corpus"
    private val pattern = intArrayOf(Int.MIN_VALUE, -1, 1, Int.MAX_VALUE, 16777217, 16777218, 0, -2)
    enum class NumericKind { SIGNED_MSB_INT32, IEEE_FLOAT32 }
    enum class EnergyExpectation { LEFT_DOMINANT, RIGHT_DOMINANT, SILENCE }
    data class EnergyWindow(val startFrame: Int, val endFrame: Int, val expected: EnergyExpectation)
    data class WavPackAssociation(val correction: File, val correctionSha256: String, val associationId: String)
    data class Case(val id: String, val channels: Int, val frames: Int, val file: File, val mediaSha256: String, val referenceSha256: String,
        val sampleRate: Int = 48000, val sourceValidBits: Int = 32, val codec: String = "WAV", val container: String = "WAV",
        val expectedPcm: ByteArray? = null, val seekMs: Long = 250, val pauseApplicable: Boolean = true,
        val nominalTailFrames: Long = 0, val operations: Set<String> = setOf("full", "seek", "repeat"),
        val channelOrderEvidence: String = "analytical", val numericKind: NumericKind = NumericKind.SIGNED_MSB_INT32,
        val wavPackAssociation: WavPackAssociation? = null, val fidelity: String? = null, val wavPackPlanId: String? = null, val wavPackExpectedAssociationId: String? = null,
        val renderedTracker: Boolean = false, val referenceKind: String = "exact_source_pcm", val energyWindows: List<EnergyWindow> = emptyList(),
        val trackerTitle: String? = null, val trackerRepeatCount: Int = 0, val trackerSettingsIdentity: String? = null) {
        val native: Boolean get() = codec != "WAV"
        fun sample(frame: Int, channel: Int): Int {
            require(frame in 0 until frames && channel in 0 until channels)
            expectedPcm?.let { bytes ->
                val offset = Math.multiplyExact(Math.addExact(Math.multiplyExact(frame, channels), channel), 4)
                return (bytes[offset].toInt() and 255) or ((bytes[offset + 1].toInt() and 255) shl 8) or
                    ((bytes[offset + 2].toInt() and 255) shl 16) or (bytes[offset + 3].toInt() shl 24)
            }
            return when (frame) {
            0 -> if (channel == 0) Int.MAX_VALUE else Int.MIN_VALUE
            frames - 1 -> if (channel == 0) 1 else -1
            else -> pattern[(frame * channels + channel) % pattern.size]
            }
        }
        fun expectedSeekFrame(): Int {
            val product = Math.multiplyExact(seekMs, sampleRate.toLong())
            return Math.toIntExact(Math.addExact(product, 999) / 1000).coerceAtMost(frames)
        }
    }
    data class Corpus(val manifest: ByteArray, val manifestSha256: String, val cases: List<Case>, val unsupportedFile: File,
        val nativeManifest: ByteArray, val nativeManifestSha256: String, val nativeProvenance: ByteArray, val nativeProvenanceSha256: String,
        val protectedInput: File, val protectedInputSha256: String, val protectedEntryOffset: Int,
        val wavPackManifest: ByteArray, val wavPackManifestSha256: String,
        val wavPackAssets: Map<String, File>, val wavPackHashes: Map<String, String>, val stockProbe: File,
        val openMptManifest: ByteArray, val openMptSourceLedger: ByteArray, val openMptLedger: ByteArray, val openMptNegatives: Map<String, File>)
    fun load(context: Context, destination: File): Corpus {
        val manifest = context.assets.open("$ROOT/manifest.json").use { readBounded(it, 4 * 1024 * 1024) }
        check(manifest.size <= 4 * 1024 * 1024)
        check(sha256(manifest) == "30561edc7092deb81a038ac8967bcf6ef436e83f38532a924f0b12a5094c7d84") { "Corpus manifest checksum mismatch" }
        val json = JSONObject(manifest.toString(Charsets.UTF_8))
        check(json.getInt("schema_version") == 1 && json.getString("corpus_id") == "development_wav32_subset")
        check(json.getInt("version") == 1 && json.getString("generator") == "analytical-pattern-v1")
        check(destination.isDirectory || destination.mkdirs())
        val seen = mutableSetOf<String>()
        val cases = json.getJSONArray("cases")
        val result = (0 until cases.length()).map { index ->
            val entry = cases.getJSONObject(index)
            val id = entry.getString("case_id")
            val name = entry.getString("file")
            require(id.matches(Regex("wav32-[12]ch")) && seen.add(id) && name == "$id.wav")
            val channels = entry.getInt("channels")
            val frames = entry.getInt("frames")
            require(channels in 1..2 && id == "wav32-${channels}ch" && frames == 24000)
            val length = entry.getInt("bytes")
            require(length == 44 + frames * channels * 4)
            val media = context.assets.open("$ROOT/$name").use { readBounded(it, length) }
            require(media.size == length && sha256(media) == entry.getString("sha256"))
            val file = File(destination, name)
            file.writeBytes(media)
            Case(id, channels, frames, file, entry.getString("sha256"), entry.getString("reference_sha256"))
        }
        require(result.size == 2 && result.map { it.channels }.toSet() == setOf(1, 2))
        val negative = json.getJSONArray("negative_cases").getJSONObject(0)
        require(negative.getString("case_id") == "wav32-3ch-unsupported" && negative.getString("file") == "wav32-3ch-unsupported.wav")
        val negativeLength = negative.getInt("bytes")
        require(negativeLength in 1..(256 * 1024 * 1024))
        val negativeBytes = context.assets.open("$ROOT/wav32-3ch-unsupported.wav").use { readBounded(it, negativeLength) }
        require(negativeBytes.size == negativeLength && sha256(negativeBytes) == negative.getString("sha256"))
        val unsupportedFile = File(destination, "wav32-3ch-unsupported.wav").also { it.writeBytes(negativeBytes) }
        val nativeManifest = context.assets.open("native-corpus/expanded/native-cases.json").use { readBounded(it, 256 * 1024) }
        val nativeManifestHash = sha256(nativeManifest)
        check(nativeManifestHash == "ec596127f6f9f29e6f0424d4e66e094f1603cde85a78408d4659645491d2a62b") { "Native case manifest checksum mismatch" }
        val provenance = context.assets.open("native-corpus/expanded/provenance.json").use { readBounded(it, 256 * 1024) }
        val provenanceHash = sha256(provenance)
        val specs = NativeCorpusManifest.parse(nativeManifest, provenance)
        fun importAsset(path: String, expectedHash: String, expectedBytes: Long): ByteArray {
            require(expectedBytes in 1..(1024 * 1024L))
            val bytes = context.assets.open("native-corpus/$path").use { readBounded(it, Math.toIntExact(expectedBytes)) }
            require(bytes.size.toLong() == expectedBytes && sha256(bytes) == expectedHash) { "Native asset identity mismatch: $path" }
            return bytes
        }
        val nativeCases = specs.map { spec ->
            require(seen.add(spec.id))
            val media = importAsset(spec.mediaPath, spec.mediaSha256, spec.mediaBytes)
            val reference = importAsset(spec.referencePath, spec.referenceSha256, spec.referenceBytes)
            val file = File(destination, "${spec.id}.media").also { it.writeBytes(media) }
            Case(spec.id, spec.channels, spec.validFrames, file, spec.mediaSha256, spec.referenceSha256,
                sampleRate = spec.sampleRate, sourceValidBits = spec.validBits, codec = spec.codec, container = spec.container,
                expectedPcm = reference, seekMs = spec.seekMs, pauseApplicable = false, nominalTailFrames = spec.tailFrames,
                operations = spec.operations, channelOrderEvidence = spec.channelEvidence)
        }
        val canonicalAlac = nativeCases.single { it.id == "alac24-mov" }
        val protectedBytes = canonicalAlac.file.readBytes()
        val protectedOffset = sampleEntryTypeOffset(protectedBytes)
        require(protectedBytes.copyOfRange(protectedOffset, protectedOffset + 4).contentEquals("alac".toByteArray()))
        "enca".toByteArray().copyInto(protectedBytes, protectedOffset)
        val protectedFile = File(destination, "alac24-protected-marker.media").also { it.writeBytes(protectedBytes) }
        val archive = WavPackCorpus.load(context, destination)
        require(archive.cases.all { seen.add(it.id) })
        val openMpt = OpenMptCorpus.load(context, destination)
        require(openMpt.cases.all { seen.add(it.id) })
        return Corpus(manifest, sha256(manifest), result + nativeCases + archive.cases + openMpt.cases, unsupportedFile, nativeManifest, nativeManifestHash, provenance, provenanceHash,
            protectedFile, sha256(protectedBytes), protectedOffset, archive.manifest, sha256(archive.manifest), archive.assets, archive.hashes, archive.stockProbe,
            openMpt.manifest, openMpt.sourceLedger, openMpt.ordinaryLedger, openMpt.negativeFiles)
    }
    /** Locate the actual stsd sample-entry FourCC in the already verified canonical M4A. */
    internal fun sampleEntryTypeOffset(bytes: ByteArray): Int {
        fun child(start: Int, end: Int, wanted: String): Pair<Int, Int> {
            var at = start
            while (at < end) {
                require(end - at >= 8)
                val size = java.nio.ByteBuffer.wrap(bytes, at, 4).order(java.nio.ByteOrder.BIG_ENDIAN).int
                require(size >= 8 && size <= end - at)
                if (String(bytes, at + 4, 4, Charsets.US_ASCII) == wanted) return at to at + size
                at += size
            }
            error("Missing $wanted")
        }
        var start = 0; var end = bytes.size
        for (name in listOf("moov", "trak", "mdia", "minf", "stbl", "stsd")) {
            val box = child(start, end, name); start = box.first + 8; end = box.second
        }
        require(end - start >= 16 && java.nio.ByteBuffer.wrap(bytes, start + 4, 4).order(java.nio.ByteOrder.BIG_ENDIAN).int == 1)
        val entry = start + 8; val size = java.nio.ByteBuffer.wrap(bytes, entry, 4).order(java.nio.ByteOrder.BIG_ENDIAN).int
        require(size >= 8 && size <= end - entry)
        return entry + 4
    }
    fun readBounded(input: InputStream, limit: Int): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var total = 0
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            require(count <= limit - total) { "Input exceeds limit" }
            total += count
            require(total <= limit) { "Input exceeds limit" }
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }
    fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
}
