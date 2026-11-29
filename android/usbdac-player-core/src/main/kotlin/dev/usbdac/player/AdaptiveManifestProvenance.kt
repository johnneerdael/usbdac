package dev.usbdac.player

import android.net.Uri
import androidx.media3.common.Format
import java.io.InputStream
import java.util.UUID

/** Manifest evidence is scoped to one actual library-created adaptive source. */
internal class AdaptiveManifestProvenance(val kind: String, private val rootUri: Uri) {
    data class Representation(val identity: String, val format: Format, val playlist: Uri?, val periodIdentity: Any? = null, val sourceIdentity: Any? = null)
    internal data class Eac3Init(val owner: Any, val representation: Any, val periodIdentity: Any,
        val request: androidx.media3.datasource.DataSpec, val effectiveUri: Uri, val extractor: Any,
        val configurations: List<AdaptiveEac3Initialization.Configuration>)
    private data class Manifest(val clear: Boolean, val discontinuity: Long, val configuration: String)
    private val identity = UUID.randomUUID().toString()
    internal val eac3Observations = AdaptiveEac3ObservationStore { currentEpoch() }
    internal val hlsSnapshots = HlsSelectedSnapshots()
    internal val hlsOpens = HlsObservedOpens { currentEpoch() }
    internal val hlsScopes = HlsProducerScopes { currentEpoch() }
    internal val hlsLoadEvents = HlsObservedLoadEvents()
    internal val hlsInitializations = HlsInitConfigurationReceipts()
    internal val hlsFragments = HlsFragmentReceipts()
    internal val hlsBoxes = HlsResourceBoxReceipts()
    private val media = LinkedHashMap<Uri, Manifest>()
    private var representations = emptyList<Representation>()
    private var masterClear = false
    private var periodIds: Map<Any, Any> = emptyMap()
    private var dashManifest: Any? = null
    private var dashPeriods: List<Any> = emptyList()
    private var revoked = false
    private var generation = 1L
    private var epoch = 0L
    private val eac3Initializations = ArrayList<Eac3Init>()
    private var eac3ConfigurationBytes = 0
    private fun advance() { check(generation < Long.MAX_VALUE); generation++ }

    @Synchronized fun beginEpoch(): Long {
        check(epoch < Long.MAX_VALUE); epoch++; revoked = false; masterClear = false; representations = emptyList(); media.clear(); periodIds = emptyMap(); dashManifest = null; dashPeriods = emptyList(); eac3Initializations.clear(); eac3ConfigurationBytes = 0; advance(); return epoch
    }
    @Synchronized fun currentEpoch(): Long = epoch
    @Synchronized fun endEpoch(expected: Long) { if (epoch == expected) revoke() }

    @Synchronized fun master(sourceEpoch: Long, clear: Boolean, values: List<Representation>, manifest: Any? = null, periods: List<Any> = emptyList()) {
        if (revoked || sourceEpoch != epoch) return
        if (!clear || values.size > 256 || values.any { it.identity.length !in 1..128 }) { revoke(); return }
        if (!masterClear || representations != values || dashManifest !== manifest) { masterClear = true; representations = values.toList(); dashManifest = manifest; dashPeriods = periods.toList(); periodIds = emptyMap(); advance() }
    }
    @Synchronized fun playlist(sourceEpoch: Long, uri: Uri, clear: Boolean, discontinuity: Long, configuration: String) {
        if (revoked || sourceEpoch != epoch) return
        if (!clear) { revoke(); return }
        if (configuration.length > 1024 || (uri !in media && media.size >= 512)) { revoke(); return }
        val next = Manifest(true, discontinuity, configuration)
        if (media[uri] != next) { media[uri] = next; advance() }
    }
    @Synchronized fun revoke() { if (!revoked) { revoked = true; advance() } }
    @Synchronized fun revoke(sourceEpoch: Long) { if (sourceEpoch == epoch) revoke() }
    @Synchronized fun observedEac3Initialization(observed: AdaptiveEac3ObservationStore.Initialization, values: List<AdaptiveEac3Initialization.Configuration>) {
        if (revoked || !masterClear || observed.epoch != epoch || values.isEmpty() || eac3Initializations.size >= 32) return
        val matches = representations.filter { it.sourceIdentity === observed.representation && it.periodIdentity === observed.periodIdentity }
        if (matches.size != 1) return
        val bytes = values.sumOf { it.dec3().size }
        if (bytes > 2 * 1024 * 1024 - eac3ConfigurationBytes) return
        eac3ConfigurationBytes += bytes
        eac3Initializations.add(Eac3Init(observed.chunkOwner, observed.representation, observed.periodIdentity,
            observed.request, observed.effectiveUri, observed.extractor, values.toList()))
    }
    /** Called on the actual chunk loader before any following mdat bytes are returned. */
    @Synchronized fun planEac3Fragment(observed: AdaptiveEac3ObservationStore.FragmentHeader, values: List<AdaptiveEac3Fragment.Run>): AdaptiveEac3ObservationStore.FragmentPlan? {
        if (revoked || !masterClear || observed.epoch != epoch || values.isEmpty()) return null
        if (representations.count { it.sourceIdentity === observed.representation && it.periodIdentity === observed.periodIdentity } != 1) return null
        val init = eac3Initializations.filter { it.owner === observed.chunkOwner && it.extractor === observed.extractor &&
            it.representation === observed.representation && it.periodIdentity === observed.periodIdentity }.singleOrNull() ?: return null
        val choices = init.configurations.flatMap { config ->
            if (config.extension == AdaptiveEac3Initialization.Extension.UNKNOWN) emptyList()
            else values.mapNotNull { run -> AdaptiveEac3Fragment.resolve(run, config)?.let { config to it } }
        }
        val choice = choices.singleOrNull() ?: return null
        if (choice.first.timeScale !in 1..Int.MAX_VALUE.toLong()) return null
        val expected = choice.second.map { sample -> AdaptiveEac3ObservationStore.ExpectedSample(sample.ordinal, sample.absoluteOffset,
            sample.size, sample.decodeTime, sample.duration, choice.first.timeScale.toInt(), sample.flags) }
        return AdaptiveEac3ObservationStore.FragmentPlan(choice.first.trackId, choice.first, expected)
    }
    @Synchronized fun timeline(sourceEpoch: Long, timeline: androidx.media3.common.Timeline) {
        if (kind != "dash" || revoked || sourceEpoch != epoch) return
        if (timeline.periodCount > 256 || timeline.periodCount != dashPeriods.size || timeline.windowCount != 1 ||
            timeline.getWindow(0, androidx.media3.common.Timeline.Window()).manifest !== dashManifest) { revoke(); return }
        val next = LinkedHashMap<Any, Any>()
        for (index in 0 until timeline.periodCount) {
            val period = timeline.getPeriod(index, androidx.media3.common.Timeline.Period(), true)
            val uid = period.uid ?: run { revoke(); return }
            val identity = dashPeriods[index]
            if (next.put(uid, identity) != null || next.values.count { it === identity } > 1) { revoke(); return }
        }
        if (periodIds != next) { periodIds = next; advance() }
    }
    internal data class Eac3Selection(val epoch: Long, val owner: Any, val representation: Any, val period: Any)
    @Synchronized fun eac3Selection(formats: List<Format>, periodUid: Any, receipt: EncodedSourceReceipt): Eac3Selection? {
        if (kind != "dash" || revoked || !receipt.isCurrent() || formats.size != 1) return null
        val period = periodIds[periodUid] ?: return null
        val selected = representations.filter { it.periodIdentity === period && it.format.id != null && it.format.id == formats[0].id }.singleOrNull() ?: return null
        val representation = selected.sourceIdentity ?: return null
        val init = eac3Initializations.filter { it.periodIdentity === period && it.representation === representation }.singleOrNull() ?: return null
        return Eac3Selection(epoch, init.owner, representation, period)
    }
    /** A mere clear Format or manifest MIME is not a representation receipt. */
    @Synchronized fun receipt(formats: List<Format>, periodUid: Any): EncodedSourceReceipt? {
        if (revoked || formats.isEmpty() || formats.size > 16 || formats.any { it.drmInitData != null || it.cryptoType != androidx.media3.common.C.CRYPTO_TYPE_NONE }) return null
        val period = if (kind == "dash") periodIds[periodUid] ?: return null else null
        val candidates = formats.map { format ->
            val candidate = if (!masterClear && kind == "hls" && formats.size == 1 && media.size == 1 && media[rootUri]?.clear == true)
                Representation("direct", format, rootUri) else {
                if (!masterClear) return null
            representations.filter { it.format.id != null && it.format.id == format.id && (kind != "dash" || it.periodIdentity === period) }.singleOrNull() ?: return null
            }
            if (candidate.format.sampleMimeType != null && format.sampleMimeType != null && candidate.format.sampleMimeType != format.sampleMimeType) return null
            if (candidate.format.codecs != null && format.codecs != null && candidate.format.codecs != format.codecs) return null
            if (candidate.format.initializationData.isNotEmpty() && format.initializationData.isNotEmpty() &&
                (candidate.format.initializationData.size != format.initializationData.size || candidate.format.initializationData.indices.any {
                    !candidate.format.initializationData[it].contentEquals(format.initializationData[it])
                })) return null
            if (candidate.playlist != null && media[candidate.playlist]?.clear != true) return null
            candidate
        }
        if (candidates.map { it.identity }.toSet().size != candidates.size) return null
        val first = formats.first()
        if (formats.any { (it.sampleMimeType != null && first.sampleMimeType != null && it.sampleMimeType != first.sampleMimeType) ||
                (it.codecs != null && first.codecs != null && it.codecs != first.codecs) ||
                (it.initializationData.isNotEmpty() && first.initializationData.isNotEmpty() &&
                    (it.initializationData.size != first.initializationData.size || it.initializationData.indices.any { n -> !it.initializationData[n].contentEquals(first.initializationData[n]) })) }) return null
        val representation = candidates.map { it.identity }.sorted().joinToString(",")
        val captured = generation
        val capturedEpoch = epoch
        return object : EncodedSourceReceipt {
            override val sourceKind = kind
            override val representationIdentity = "$identity:$representation"
            override val generation = captured
            override val clear = true
            override fun isCurrent(): Boolean = synchronized(this@AdaptiveManifestProvenance) { !revoked && epoch == capturedEpoch && generation == captured }
        }
    }
}

/** Observe bytes actually consumed by the configured parser; never truncate its input. */
internal class ManifestEvidenceInput(private val upstream: InputStream) : InputStream() {
    private val copy = java.io.ByteArrayOutputStream()
    private var overflow = false
    var reachedEof = false; private set
    override fun read(): Int {
        val value = upstream.read()
        if (value < 0) reachedEof = true else record(byteArrayOf(value.toByte()), 0, 1)
        return value
    }
    override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
        val count = upstream.read(bytes, offset, length)
        if (count < 0) reachedEof = true else if (count > 0) record(bytes, offset, count)
        return count
    }
    private fun record(bytes: ByteArray, offset: Int, count: Int) {
        if (overflow) return
        if (count > 2 * 1024 * 1024 - copy.size()) { overflow = true; copy.reset(); return }
        copy.write(bytes, offset, count)
    }
    fun completeText(): String? {
        if (overflow || !reachedEof) return null
        return try { Charsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(copy.toByteArray())).toString() }
        catch (_: java.nio.charset.CharacterCodingException) { null }
    }
    override fun close() = upstream.close()
}
