package dev.usbdac.player

import android.media.AudioFormat
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

/** Purpose and source profile are explicit; no receipt proves audio or receiver output by itself. */
enum class IecPurpose { PHYSICAL_QUALIFICATION_ATTEMPT, CONFIRMED_PLAYBACK, VIRTUAL_ONLY }
enum class IecCodec { AC3, EAC3_BASE }
data class IecAttachment(val id: Int, val type: Int, val address: String?)
data class IecStableRoute(val model: String, val firmware: String, val topology: String, val settingsRevision: String)
data class IecAttributes(val usage: Int, val contentType: Int, val flags: Int, val allowedCapturePolicy: Int,
    val spatializationBehavior: Int, val contentSpatialized: Boolean, val hapticChannelsMuted: Boolean)
data class IecCarrier(val encoding: Int, val sampleRate: Int, val channelMask: Int)
data class IecProfileRow(val carrier: IecCarrier, val sourceCodecs: Set<IecCodec>, val encapsulation: Int,
    val attachment: IecAttachment, val provenance: String)
/** Only a reviewed host-record admission implementation may construct these; a caller Boolean is not proof. */
class IecReviewedTransport internal constructor(val id: String, val route: IecStableRoute, val codec: IecCodec,
    val carrier: IecCarrier, val attributes: IecAttributes, val evidenceRevision: String, val expiresAtMs: Long)
class IecQualification internal constructor(val id: String, val route: IecStableRoute, val codec: IecCodec,
    val carrier: IecCarrier, val attributes: IecAttributes, val profileRevision: String, val expiresAtMs: Long)
data class IecSeekAction(val actionId: Long, val positionMs: Long, val sourceAuIndex: Int, val firstAuSha256: String)
data class IecRequest(val purpose: IecPurpose, val playerId: String, val planId: String, val codec: IecCodec,
    val carrier: IecCarrier, val attributes: IecAttributes, val attachment: IecAttachment?, val stableRoute: IecStableRoute?,
    val routeGeneration: Long, val contentId: String, val actionId: String, val deadlineMs: Long, val byteCap: Long, val burstCap: Long,
    val contentUriSha256: String? = null, val contentFirstAuSha256: String? = null, val contentAuSha256: List<String> = emptyList(), val selectedProfiles: List<IecProfileRow> = emptyList(), val reviewedTransport: IecReviewedTransport? = null,
    val qualification: IecQualification? = null, val virtualFactoryOnly: Boolean = false,
    val explicitQualificationAction: Boolean = false, val permittedSeekActions: List<IecSeekAction> = emptyList(),
    val requiredSeekActionIds: Set<Long> = emptySet())

internal data class IecLiveFacts(val policy: CustomIecPolicy, val attachment: IecAttachment?, val stableRoute: IecStableRoute?, val routeGeneration: Long,
    val selectedProfiles: List<IecProfileRow> = emptyList())
/** Opaque core reservation; callers cannot mint a matching in-flight write. */
class IecWriteReservation internal constructor(internal val id: Long, val requestedBytes: Int, internal val startsBurst: Boolean)
/** Opaque receipt: core owns issuance and the live-facts provider. */
class IecAuthorization internal constructor(internal val request: IecRequest, private val policyNames: Set<String>,
    val issuedAtMs: Long, val expiresAtMs: Long, private val requireLiveProfile: Boolean, private val refreshFacts: () -> Unit,
    private val liveFacts: () -> IecLiveFacts) {
    val codec: IecCodec get() = request.codec
    val purpose: IecPurpose get() = request.purpose
    val carrier: IecCarrier get() = request.carrier
    val attachment: IecAttachment? get() = request.attachment
    val attributes: IecAttributes get() = request.attributes
    val routeGeneration: Long get() = request.routeGeneration
    private var bytes = 0L
    private var bursts = 0L
    private var nextReservation = 0L
    private var inFlight: IecWriteReservation? = null
    private val completionClaimed = AtomicBoolean(false)
    internal val physicalLedger=IecPhysicalLedger(this)
    internal fun claimTerminalCompletion(): Boolean = completionClaimed.compareAndSet(false,true)
    fun refreshForOpen(): Boolean { refreshFacts(); return valid(android.os.SystemClock.elapsedRealtime()) }
    @Synchronized fun valid(nowMs: Long): Boolean {
        val live = liveFacts()
        return nowMs >= issuedAtMs && nowMs <= expiresAtMs && live.policy.enabled &&
            live.policy.codecs == policyNames && live.attachment == request.attachment &&
            live.stableRoute == request.stableRoute && live.routeGeneration == request.routeGeneration &&
            (!requireLiveProfile || live.selectedProfiles.any { it.attachment==request.attachment && it.carrier==request.carrier &&
                it.encapsulation==0 && request.codec in it.sourceCodecs && it.provenance.isNotBlank() })
    }
    /** Reserve before the real write; only one output call may be in flight. */
    @Synchronized internal fun reserveWrite(nowMs: Long, requestedBytes: Int, startsBurst: Boolean): IecWriteReservation? {
        if (!valid(nowMs) || inFlight!=null || requestedBytes<=0 || requestedBytes%4!=0 ||
            requestedBytes.toLong()>request.byteCap-bytes || (startsBurst && bursts>=request.burstCap)) return null
        if(nextReservation==Long.MAX_VALUE) return null
        return IecWriteReservation(++nextReservation,requestedBytes,startsBurst).also { inFlight=it }
    }
    /** Settle the already-authorized call even if deadline/route changed while it was in flight. */
    @Synchronized internal fun settleWrite(reservation: IecWriteReservation, actualBytes: Long): Boolean {
        if(inFlight !== reservation || actualBytes<0) return false
        val representable=bytes<=Long.MAX_VALUE-actualBytes
        bytes=if(representable) bytes+actualBytes else Long.MAX_VALUE
        if(reservation.startsBurst && actualBytes>0 && bursts<Long.MAX_VALUE) bursts++
        inFlight=null
        return representable && actualBytes<=reservation.requestedBytes.toLong() && actualBytes%4L==0L
    }
    /** Synthetic accounting is deliberately unavailable for a physical receipt. */
    fun reserveVirtualWrite(nowMs: Long, requestedBytes: Int, startsBurst: Boolean): IecWriteReservation? =
        if(purpose==IecPurpose.VIRTUAL_ONLY) reserveWrite(nowMs,requestedBytes,startsBurst) else null
    fun settleVirtualWrite(reservation: IecWriteReservation, actualBytes: Long): Boolean =
        purpose==IecPurpose.VIRTUAL_ONLY && settleWrite(reservation,actualBytes)
    @Synchronized fun submittedBytes(): Long = bytes
    @Synchronized fun submittedBursts(): Long = bursts
    internal fun expectedContentHash(index: Int): String? = if(request.purpose==IecPurpose.PHYSICAL_QUALIFICATION_ATTEMPT) request.contentAuSha256.getOrNull(index) else null
    internal fun seekStartIndex(actionId: Long): Int = if(request.purpose==IecPurpose.PHYSICAL_QUALIFICATION_ATTEMPT)
        request.permittedSeekActions.firstOrNull { it.actionId==actionId }?.sourceAuIndex ?: -1 else 0
    internal fun firstAuHash(): String? = if(request.purpose==IecPurpose.PHYSICAL_QUALIFICATION_ATTEMPT) request.contentFirstAuSha256 else null
    internal fun seekAuHash(actionId: Long): String? = if(request.purpose==IecPurpose.PHYSICAL_QUALIFICATION_ATTEMPT)
        request.permittedSeekActions.firstOrNull { it.actionId==actionId }?.firstAuSha256 else null
    private val consumedSeekActions=mutableSetOf<Long>()
    @Synchronized internal fun nextSeekAction(positionMs: Long, fallback: Long): Long? =
        if(request.purpose==IecPurpose.PHYSICAL_QUALIFICATION_ATTEMPT)
            request.permittedSeekActions.firstOrNull { it.positionMs==positionMs && it.actionId !in consumedSeekActions }?.actionId
        else fallback
    @Synchronized internal fun claimSeek(actionId: Long, positionMs: Long): Boolean {
        if(actionId<0 || positionMs<0 || consumedSeekActions.size>=4096 || actionId in consumedSeekActions) return false
        if(request.purpose==IecPurpose.PHYSICAL_QUALIFICATION_ATTEMPT && request.permittedSeekActions.none { it.actionId==actionId && it.positionMs==positionMs }) return false
        consumedSeekActions+=actionId; return true
    }
}
internal object IecCoreAuthority {
    const val MAX_ATTEMPT_MS = 120_000L
    const val MAX_ATTEMPT_BURSTS = MAX_ATTEMPT_MS / 32L
    const val MAX_VIRTUAL_BYTES = 4L * 1024 * 1024
    const val MAX_VIRTUAL_BURSTS = 128L
    private data class Checked(val request: IecRequest, val names: Set<String>, val expiry: Long, val requireLiveProfile: Boolean)
    private fun validate(enginePolicy: EnginePolicy, input: IecRequest, nowMs: Long, liveAtIssue: IecLiveFacts): Checked {
        require(input.selectedProfiles.size<=64 && input.contentAuSha256.size<=3750 && input.contentAuSha256.all { it.matches(Regex("[0-9a-f]{64}")) } && input.permittedSeekActions.size<=64 && input.permittedSeekActions.all { it.sourceAuIndex>=0 && it.sourceAuIndex<input.contentAuSha256.size && it.firstAuSha256==input.contentAuSha256[it.sourceAuIndex] && it.firstAuSha256.matches(Regex("[0-9a-f]{64}")) } && input.permittedSeekActions.map { it.actionId }.toSet().size==input.permittedSeekActions.size && input.requiredSeekActionIds.all { id -> input.permittedSeekActions.any { it.actionId==id } } && input.selectedProfiles.all { it.sourceCodecs.size<=2 && it.provenance.length<=1024 })
        val request=input.copy(contentAuSha256=Collections.unmodifiableList(input.contentAuSha256.toList()), selectedProfiles=Collections.unmodifiableList(input.selectedProfiles.map { it.copy(sourceCodecs=Collections.unmodifiableSet(it.sourceCodecs.toSet())) }),
            permittedSeekActions=Collections.unmodifiableList(input.permittedSeekActions.toList()), requiredSeekActionIds=Collections.unmodifiableSet(input.requiredSeekActionIds.toSet()))
        val policy=enginePolicy.customIec
        val names=Collections.unmodifiableSet(policy.codecs.toSet())
        require(policy.enabled && request.codec.name in names) { "IEC policy disabled" }
        require(listOf(request.playerId,request.planId,request.contentId,request.actionId).all { it.isNotBlank() && it.length<=256 })
        require(nowMs >= 0 && request.deadlineMs > nowMs && request.byteCap > 0 && request.burstCap > 0)
        if (request.purpose == IecPurpose.PHYSICAL_QUALIFICATION_ATTEMPT) {
            val duration=request.deadlineMs-nowMs
            val burstBytes=if(request.codec==IecCodec.AC3) 6144L else 24576L
            require(duration<=MAX_ATTEMPT_MS && request.burstCap<=MAX_ATTEMPT_BURSTS &&
                request.burstCap<=((duration+31)/32) && request.byteCap<=request.burstCap*burstBytes)
        }
        if (request.purpose == IecPurpose.VIRTUAL_ONLY) require(request.deadlineMs-nowMs<=MAX_ATTEMPT_MS &&
            request.byteCap<=MAX_VIRTUAL_BYTES && request.burstCap<=MAX_VIRTUAL_BURSTS)
        val expectedRate=if(request.codec==IecCodec.AC3) 48000 else 192000
        require(request.carrier==IecCarrier(AudioFormat.ENCODING_IEC61937,expectedRate,AudioFormat.CHANNEL_OUT_STEREO))
        var expiry=request.deadlineMs
        var requireLiveProfile=false
        when(request.purpose) {
            IecPurpose.VIRTUAL_ONLY -> require(request.virtualFactoryOnly && request.attachment==null && request.stableRoute==null && request.qualification==null && request.reviewedTransport==null)
            IecPurpose.PHYSICAL_QUALIFICATION_ATTEMPT, IecPurpose.CONFIRMED_PLAYBACK -> {
                val device=requireNotNull(request.attachment); val route=requireNotNull(request.stableRoute)
                require(!request.virtualFactoryOnly && listOf(route.model,route.firmware,route.topology,route.settingsRevision).all { it.isNotBlank() && it.length<=256 })
                val profileProof=liveAtIssue.selectedProfiles.any { it.attachment==device && it.carrier==request.carrier && it.encapsulation==0 && request.codec in it.sourceCodecs && it.provenance.isNotBlank() }
                requireLiveProfile=profileProof
                val reviewed=request.reviewedTransport?.let { it.id.isNotBlank() && it.evidenceRevision.isNotBlank() && it.route==route && it.codec==request.codec &&
                    it.carrier==request.carrier && it.attributes==request.attributes && it.expiresAtMs>=nowMs } == true
                require(profileProof || reviewed) { "Selected device carrier/source evidence unavailable" }
                if (!profileProof && reviewed) expiry=minOf(expiry,requireNotNull(request.reviewedTransport).expiresAtMs)
                if(request.purpose==IecPurpose.PHYSICAL_QUALIFICATION_ATTEMPT) require(request.explicitQualificationAction && request.qualification==null &&
                    request.contentUriSha256?.matches(Regex("[0-9a-f]{64}"))==true && request.contentAuSha256.isNotEmpty() &&
                    request.contentFirstAuSha256==request.contentAuSha256.first())
                else {
                    val q=requireNotNull(request.qualification)
                    require(q.id.isNotBlank() && q.profileRevision.isNotBlank() && q.route==route && q.codec==request.codec &&
                        q.carrier==request.carrier && q.attributes==request.attributes && q.expiresAtMs>=nowMs)
                    expiry=minOf(expiry,q.expiresAtMs)
                }
            }
        }
        require(liveAtIssue.policy.enabled && liveAtIssue.policy.codecs == names && liveAtIssue.attachment == request.attachment &&
            liveAtIssue.stableRoute == request.stableRoute && liveAtIssue.routeGeneration == request.routeGeneration &&
            (!requireLiveProfile || liveAtIssue.selectedProfiles.any { it.attachment == request.attachment && it.carrier == request.carrier &&
                it.encapsulation == 0 && request.codec in it.sourceCodecs && it.provenance.isNotBlank() })) { "Live IEC facts changed" }
        return Checked(request, names, expiry, requireLiveProfile)
    }
    /** Validates only immutable eligibility; returns no authority, budget or source admission. */
    fun prospective(enginePolicy: EnginePolicy, request: IecRequest, nowMs: Long, facts: IecLiveFacts) {
        validate(enginePolicy, request, nowMs, facts)
    }
    fun issue(enginePolicy: EnginePolicy, input: IecRequest, nowMs: Long, refreshFacts: () -> Unit = {}, liveFacts: () -> IecLiveFacts): IecAuthorization {
        val checked = validate(enginePolicy, input, nowMs, liveFacts())
        return IecAuthorization(checked.request, checked.names, nowMs, checked.expiry, checked.requireLiveProfile, refreshFacts, liveFacts)
            .also { require(it.valid(nowMs)) { "Live IEC facts changed" } }
    }
}

/** One internally inspected and admitted source AU, bound to the player's active generation. */
data class IecSourceFacts(val codec: IecCodec, val generation: Long, val payloadSha256: String,
    val occurrenceToken: String, val admission: IecAdmittedSource, val binding: IecOccurrenceBinding, val periodUid: Any, val windowSequence: Long, val trackKey: String,
    val formatRevision: Long, val sourcePtsUs: Long, val sampleIndex: Long)
class IecFirstAuBinding internal constructor(private val owner: IecAuthorization, private val facts: IecSourceFacts) {
    fun matches(authorization: IecAuthorization, candidate: IecSourceFacts, nowMs: Long): Boolean =
        owner === authorization && facts == candidate && facts.codec == authorization.codec && authorization.valid(nowMs)
}
/** Core installs this callback only inside the admitted source renderer; it is not a public host mint. */
fun interface IecFirstAuBinder { fun bind(facts: IecSourceFacts): IecFirstAuBinding? }
internal fun IecAuthorization.bindFirstAu(facts: IecSourceFacts, expectedGeneration: Long, expectedSha256: String?, nowMs: Long): IecFirstAuBinding? {
    if (!valid(nowMs) || facts.generation != expectedGeneration || facts.codec != codec || facts.admission.contentId != request.contentId || facts.admission.uriSha256 != request.contentUriSha256 || facts.binding.admission !== facts.admission || facts.binding.generation != facts.generation || facts.binding.outerPeriodUid != facts.periodUid || facts.binding.windowSequence != facts.windowSequence || facts.admission.windowSequence != facts.windowSequence ||
        (expectedSha256!=null && facts.payloadSha256!=expectedSha256) ||
        !facts.payloadSha256.matches(Regex("[0-9a-f]{64}")) || facts.occurrenceToken.length !in 1..128 ||
        facts.trackKey.length !in 1..128 || facts.windowSequence < 0 || facts.sampleIndex < 0 || facts.sourcePtsUs < 0) return null
    return IecFirstAuBinding(this, facts)
}
