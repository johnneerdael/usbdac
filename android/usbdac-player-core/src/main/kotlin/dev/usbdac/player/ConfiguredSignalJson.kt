package dev.usbdac.player

import org.json.JSONObject

/** Schema 1 encoder. The fixed core with 17 limitation codes and two 32-role layouts is <4352 bytes. */
object ConfiguredSignalJson {
    val roles = setOf("FRONT_LEFT","FRONT_RIGHT","FRONT_CENTER","LOW_FREQUENCY","BACK_LEFT","BACK_RIGHT","FRONT_LEFT_OF_CENTER","FRONT_RIGHT_OF_CENTER","BACK_CENTER","SIDE_LEFT","SIDE_RIGHT","TOP_CENTER","TOP_FRONT_LEFT","TOP_FRONT_CENTER","TOP_FRONT_RIGHT","TOP_BACK_LEFT","TOP_BACK_CENTER","TOP_BACK_RIGHT","TOP_FRONT_LEFT_OF_CENTER","TOP_FRONT_RIGHT_OF_CENTER","LEFT_LOW_FREQUENCY","RIGHT_LOW_FREQUENCY","TOP_SIDE_LEFT","TOP_SIDE_RIGHT","BOTTOM_CENTER","BACK_LEFT_OF_CENTER","BACK_RIGHT_OF_CENTER","SURROUND_DIRECT_LEFT","SURROUND_DIRECT_RIGHT","WIDE_LEFT","WIDE_RIGHT","LOW_FREQUENCY_2")
    val limitations = setOf("source_precision_unknown","source_precision_not_preserved","layout_unknown","output_tuple_unavailable","route_not_observed","physical_acceptance_unknown","accepted_tail_presentation_unknown","presentation_counter_estimate","source_to_wire_not_invertible","gain_limited","hardware_readback_unknown","restoration_deferred","retirement_unresolved","summary_omitted","receiver_rendering_unknown","report_fact_unavailable","report_detail_omitted")
    private val enumValues = mapOf(
        ConfiguredRequestedPcm::class.java to setOf("ANDROID_SYSTEM","SELECTED_DIGITAL","USB_PREFERRED","USB_REQUIRED"),
        ConfiguredRequestedDrm::class.java to setOf("FOLLOW_PCM","ANDROID","USB_PLATFORM_SECURITY","USB_PREFER_L3"),
        ConfiguredSecurity::class.java to setOf("PLATFORM_DEFAULT","PREFER_L3"),
        ConfiguredDrmTarget::class.java to setOf("ANDROID","SELECTED_DIGITAL","USB_PREFERRED","USB_REQUIRED"),
        ConfiguredSessionTrust::class.java to setOf("UNKNOWN","READABLE_PCM","SECURE_DECODER_REQUIRED"),
        ConfiguredActualOutput::class.java to setOf("DIRECT_USB","ANDROID_SYSTEM","SELECTED_DIGITAL"),
        ConfiguredSignalPhase::class.java to setOf("PENDING","ACTIVE","DRAINING","RETIRING","WAITING","ENDED","FAILED","UNRESOLVED"),
        ConfiguredPcmKind::class.java to setOf("SIGNED_INTEGER","IEEE_FLOAT"),
        ConfiguredLayoutEvidence::class.java to setOf("SOURCE_HEADER","DECODER_LAYOUT","TRUSTED_CALLER","UNKNOWN"),
        ConfiguredTargetEncoding::class.java to setOf("PCM_SIGNED","PCM_UNSIGNED8","PCM_FLOAT32","DOP","NATIVE_DSD","PLATFORM_ENCODED"),
        ConfiguredRouteEvidence::class.java to setOf("DIRECT_ATTACHMENT","OBSERVED_AUDIO_TRACK","REQUEST_ONLY","UNKNOWN"),
        ConfiguredFrameDomain::class.java to setOf("SOURCE","PLAYABLE","TRANSFORM","WIRE","ANDROID"),
        ConfiguredProgressCertainty::class.java to setOf("EXACT_ACCEPTANCE","ACCEPTANCE_UNKNOWN","PRESENTATION_ESTIMATE","PRESENTATION_UNKNOWN","UNAVAILABLE"),
        ConfiguredVolumeContinuity::class.java to setOf("RETAINED_HARDWARE","LIMITED_HARDWARE_GAIN","BEST_EFFORT_OTHER_ROUTE"),
        ConfiguredRestoration::class.java to setOf("NOT_REQUESTED","KEPT","OWNED_SESSION","DEFERRED","COMPLETE","UNAVAILABLE","UNRESOLVED"),
        ConfiguredProcessing::class.java to setOf("NONE","BIT_EXACT_REPACK","LOSSLESS_CONVERSION","LOSSY_CONVERSION","UNKNOWN"),
        ConfiguredPayload::class.java to setOf("DECODED_CHANNEL_PCM","PLATFORM_ENCODED_ORIGINAL","CUSTOM_IEC"),
        ConfiguredSourceRangeMapping::class.java to setOf("FRAME_PRESERVING","COOBSERVED_SHARED_DEPENDENCIES","UNAVAILABLE"))
    private fun json(value: Any?): String = when (value) {
        null -> "null"
        is String -> JSONObject.quote(value)
        is Enum<*> -> { require(enumValues[value.javaClass]?.contains(value.name) == true); JSONObject.quote(value.name) }
        is Boolean, is Int, is Long -> value.toString()
        is Double -> { require(value.isFinite() && value.toString().length <= 32); value.toString() }
        is List<*> -> value.joinToString(",", "[", "]") { json(it) }
        is ObjectFields -> value.entries.joinToString(",", "{", "}") { (key, v) -> JSONObject.quote(key) + ":" + json(v) }
        else -> error("Unsupported configured signal value")
    }
    private class ObjectFields(val entries: List<Pair<String, Any?>>)
    private fun obj(vararg values: Pair<String, Any?>) = ObjectFields(values.toList())
    private fun positive(value: Long?) { require(value == null || value > 0) }
    private fun nonnegative(value: Long?) { require(value == null || value >= 0) }
    private fun bounded(value: String?, bytes: Int) {
        if (value == null) return
        require(value.isNotEmpty() && value.none { Character.isISOControl(it) })
        var index = 0
        while (index < value.length) {
            val ch = value[index]
            if (Character.isHighSurrogate(ch)) { require(index + 1 < value.length && Character.isLowSurrogate(value[index + 1])); index += 2 }
            else { require(!Character.isLowSurrogate(ch)); index++ }
        }
        require(value.toByteArray(Charsets.UTF_8).size <= bytes)
    }
    private fun layout(value: List<String>?, channels: Int) { require(value == null || value.size == channels && value.size <= 32 && value.distinct().size == value.size && value.all { it in roles }) }
    private fun range(value: ConfiguredSignalRange?, domains: Set<ConfiguredFrameDomain>): Any? = value?.let {
        require(it.domain in domains && it.epoch >= 0 && it.start >= 0 && it.endExclusive >= it.start)
        obj("domain" to it.domain,"epoch" to it.epoch,"start" to it.start,"endExclusive" to it.endExclusive)
    }
    private fun encode(snapshot: ConfiguredSignalSnapshot): String {
        require(snapshot.revision > 0)
        if (!snapshot.active) { require(!snapshot.terminal); return json(obj("schemaVersion" to 1,"active" to false,"revision" to snapshot.revision,"terminal" to false)) }
        val b = requireNotNull(snapshot.binding); val r = requireNotNull(snapshot.routing); val l = requireNotNull(snapshot.limitations)
        require(b.visit > 0 && b.selectionRevision > 0); positive(b.configurationRevision); positive(b.volumeGeneration); nonnegative(b.ledgerEpoch); nonnegative(b.outputEpoch)
        val binding = obj("visit" to b.visit,"selectionRevision" to b.selectionRevision,"configurationRevision" to b.configurationRevision,"ledgerEpoch" to b.ledgerEpoch,"outputEpoch" to b.outputEpoch,"volumeGeneration" to b.volumeGeneration)
        val routing = obj("requestedPcm" to r.requestedPcm,"requestedDrm" to r.requestedDrm,"requestedSecurity" to r.requestedSecurity,"effectivePcm" to r.effectivePcm,"effectiveDrmTarget" to r.effectiveDrmTarget,"effectiveSecurity" to r.effectiveSecurity,"sessionTrust" to r.sessionTrust,"actualOutput" to r.actualOutput,"phase" to r.phase)
        val decoded = snapshot.decoded?.let { d ->
            require(d.containerBits in setOf(8,16,24,32,64) && d.rateHz in 1..768000 && d.channels in 1..32)
            require(d.validBits == null || d.kind == ConfiguredPcmKind.SIGNED_INTEGER && d.validBits in 1..d.containerBits)
            require(d.sourceValidBits == null || d.sourceValidBits in 1..64)
            layout(d.layout,d.channels); require(d.layout == null || d.layoutEvidence != null && d.layoutEvidence != ConfiguredLayoutEvidence.UNKNOWN)
            obj("kind" to d.kind,"containerBits" to d.containerBits,"validBits" to d.validBits,"sourceValidBits" to d.sourceValidBits,"rateHz" to d.rateHz,"channels" to d.channels,"layout" to d.layout,"layoutEvidence" to d.layoutEvidence)
        }
        val target = snapshot.target?.let { t ->
            require(t.channels in 1..32 && (t.rateHz == null || t.rateHz in 1..12288000) && (t.counterRateHz == null || t.counterRateHz in 1..12288000) && (t.slotBytes == null || t.slotBytes in 1..8) && (t.validBits == null || t.validBits in 1..64))
            require(t.encoding != ConfiguredTargetEncoding.PCM_FLOAT32 || t.validBits == null && (t.slotBytes == null || t.slotBytes == 4))
            require(t.encoding !in setOf(ConfiguredTargetEncoding.PCM_SIGNED, ConfiguredTargetEncoding.PCM_UNSIGNED8, ConfiguredTargetEncoding.PCM_FLOAT32) ||
                t.validBits == null || t.slotBytes == null || t.validBits <= t.slotBytes * 8)
            require(t.encoding !in setOf(ConfiguredTargetEncoding.PCM_SIGNED, ConfiguredTargetEncoding.PCM_UNSIGNED8, ConfiguredTargetEncoding.PCM_FLOAT32) ||
                t.rateHz == null || t.counterRateHz == null || t.rateHz == t.counterRateHz)
            layout(t.layout,t.channels); bounded(t.observedRoute,64)
            obj("encoding" to t.encoding,"rateHz" to t.rateHz,"counterRateHz" to t.counterRateHz,"channels" to t.channels,"slotBytes" to t.slotBytes,"validBits" to t.validBits,"layout" to t.layout,"observedRoute" to t.observedRoute,"routeEvidence" to t.routeEvidence)
        }
        val progress = snapshot.progress?.let { p ->
            require(p.summaries.size <= 2); nonnegative(p.pendingFrames)
            val phys = setOf(ConfiguredFrameDomain.WIRE, ConfiguredFrameDomain.ANDROID)
            require(listOfNotNull(p.accepted,p.presented).isEmpty() || b.outputEpoch != null)
            require(b.outputEpoch == null || listOfNotNull(p.accepted,p.presented).all { it.epoch == b.outputEpoch })
            if (p.accepted != null && p.presented != null) require(p.presented.domain == p.accepted.domain &&
                p.presented.epoch == p.accepted.epoch && p.presented.start >= p.accepted.start && p.presented.endExclusive <= p.accepted.endExclusive)
            val summaries = p.summaries.map { s -> obj("source" to range(s.source,setOf(ConfiguredFrameDomain.SOURCE)),"playable" to range(s.playable,setOf(ConfiguredFrameDomain.PLAYABLE)),"generated" to range(s.generated,setOf(ConfiguredFrameDomain.TRANSFORM)),"accepted" to range(s.accepted,phys),"sharedDependencies" to s.sharedDependencies,"terminal" to s.terminal) }
            obj("source" to range(p.source,setOf(ConfiguredFrameDomain.SOURCE)),"playable" to range(p.playable,setOf(ConfiguredFrameDomain.PLAYABLE)),"generated" to range(p.generated,setOf(ConfiguredFrameDomain.TRANSFORM)),"accepted" to range(p.accepted,phys),"presented" to range(p.presented,phys),"pendingFrames" to p.pendingFrames,"certainty" to p.certainty,"summaries" to summaries)
        }
        val volume = snapshot.volume?.let { v ->
            listOf(v.playerGain,v.deviceLevel,v.duck).forEach { require(it == null || it.isFinite() && it in 0.0..1.0) }
            listOf(v.desiredDb,v.observedDb).forEach { require(it == null || it.isFinite() && it in -256.0..64.0) }
            obj("playerGain" to v.playerGain,"deviceLevel" to v.deviceLevel,"muted" to v.muted,"duck" to v.duck,"desiredDb" to v.desiredDb,"observedDb" to v.observedDb,"continuity" to v.continuity,"restoration" to v.restoration)
        }
        val codec = snapshot.codec?.let { c ->
            bounded(c.inputMime,96); bounded(c.decoder,128); bounded(c.engineVersion,96); bounded(c.settings,128)
            require(c.inputMime == null || c.inputMime.startsWith("audio/") && c.inputMime.all { it in 'a'..'z' || it in '0'..'9' || it in "/._+-" }); require(c.receiverAtmos == null)
            obj("inputMime" to c.inputMime,"decoder" to c.decoder,"engineVersion" to c.engineVersion,"settings" to c.settings,"processing" to c.processing,"payload" to c.payload,"jocMetadataPresent" to c.jocMetadataPresent,"receiverAtmos" to null)
        }
        require(l.omittedSummaryCount >= 0 && l.codes.size <= 17 && l.codes == l.codes.distinct().sorted() && l.codes.all { it in limitations })
        val limitation = obj("codes" to l.codes,"omittedSummaryCount" to l.omittedSummaryCount,"acceptedPresentationUnknown" to l.acceptedPresentationUnknown,"sourceRangeMapping" to l.sourceRangeMapping)
        return json(obj("schemaVersion" to 1,"active" to true,"revision" to snapshot.revision,"terminal" to snapshot.terminal,"binding" to binding,"routing" to routing,"decoded" to decoded,"target" to target,"progress" to progress,"volume" to volume,"codec" to codec,"limitations" to limitation))
    }
    private fun <T> frozen(values: List<T>?): List<T>? = values?.let { java.util.Collections.unmodifiableList(it.toList()) }
    private fun freeze(input: ConfiguredSignalSnapshot): ConfiguredSignalSnapshot = input.copy(
        decoded = input.decoded?.let { it.copy(layout = frozen(it.layout)) },
        target = input.target?.let { it.copy(layout = frozen(it.layout)) },
        progress = input.progress?.let { it.copy(summaries = checkNotNull(frozen(it.summaries))) },
        limitations = input.limitations?.let { it.copy(codes = checkNotNull(frozen(it.codes))) })
    /** Apply deterministic optional-detail omission and return exactly the object that is sent. */
    fun bounded(input: ConfiguredSignalSnapshot): Pair<ConfiguredSignalSnapshot, String> {
        var value = freeze(input)
        fun attempt(): String = encode(value)
        var body = attempt()
        fun tooLarge() = body.toByteArray(Charsets.UTF_8).size > 8192
        if (tooLarge()) {
            var codec = value.codec
            for (field in 0..3) {
                if (!tooLarge()) break
                value = when (field) {
                    0 -> { codec = codec?.copy(settings = null); value.copy(codec = codec) }
                    1 -> { codec = codec?.copy(engineVersion = null); value.copy(codec = codec) }
                    2 -> { codec = codec?.copy(decoder = null); value.copy(codec = codec) }
                    else -> value.copy(target = value.target?.copy(observedRoute = null))
                }
                value = value.copy(limitations = value.limitations?.let { it.copy(codes = (it.codes + "report_detail_omitted").distinct().sorted()) })
                body = attempt()
            }
        }
        while (tooLarge() && value.progress?.summaries?.isNotEmpty() == true) {
            val summaries = checkNotNull(value.progress).summaries.dropLast(1)
            value = value.copy(progress = value.progress?.copy(summaries = summaries), limitations = value.limitations?.let {
                it.copy(codes = (it.codes + "report_detail_omitted" + "summary_omitted").distinct().sorted(), omittedSummaryCount = Math.addExact(it.omittedSummaryCount, 1))
            })
            body = attempt()
        }
        require(!tooLarge())
        return freeze(value) to body
    }
}
