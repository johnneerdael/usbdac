package dev.usbdac.player

/** Per-player IEC decision state; no source/track object is retained across a seek epoch. */
internal class IecLifecycle(private val authority: IecAuthorization) {
    internal fun authorization()=authority
    internal fun nextSeekAction(positionMs: Long, fallback: Long)=authority.nextSeekAction(positionMs,fallback)
    enum class State { AWAITING_AU, PREPARING, ACTIVE, SEEK_RETIRING, TERMINAL, CLOSED }
    data class Snapshot(val state: State, val generation: Long, val seekPositionMs: Long?, val retired: Boolean, val seekAcknowledged: Boolean)
    private var state=State.AWAITING_AU
    private var generation=1L
    private var first: IecFirstAuBinding?=null
    private var expectedFirstSha: String?=authority.firstAuHash()
    private var firstFacts: IecSourceFacts?=null
    private var expectedSampleIndex=0L
    private var manifestBase=0
    private var expectedSeek: Long?=null
    private var retired=false
    private var sourceAcknowledged=false
    private var occurrence: IecOccurrenceBinding?=null
    private data class BurstTicket(val facts: IecSourceFacts, val ordinal: Int)
    private val burstTickets=ArrayDeque<BurstTicket>()
    @Synchronized fun permitsOutput(epoch: Long): Boolean = generation==epoch && state in setOf(State.PREPARING,State.ACTIVE)
    @Synchronized internal fun retiringForSeek(oldEpoch: Long): Boolean = oldEpoch!=Long.MAX_VALUE && generation==oldEpoch+1 && state==State.SEEK_RETIRING
    @Synchronized fun snapshot() = Snapshot(state,generation,expectedSeek,retired,sourceAcknowledged)
    @Synchronized fun bindOccurrence(stream: IecAdmittedSampleStream, outerPeriodUid: Any, windowSequence: Long): IecOccurrenceBinding? {
        if(state !in setOf(State.AWAITING_AU,State.SEEK_RETIRING,State.PREPARING,State.ACTIVE)) return null
        val actual=stream as? AdmittedSampleStream ?: return null
        val admission=actual.iecAdmittedSource() ?: return null
        if(admission.windowSequence!=windowSequence || admission.contentId!=authority.request.contentId || admission.uriSha256!=authority.request.contentUriSha256) return null
        val old=occurrence
        if(old!=null) return old.takeIf { it.stream===actual && it.admission===admission && it.outerPeriodUid==outerPeriodUid && it.windowSequence==windowSequence && it.generation==generation }
        return IecOccurrenceBinding(actual,admission,outerPeriodUid,windowSequence,generation).also { occurrence=it }
    }
    @Synchronized fun bindFirst(facts: IecSourceFacts, nowMs: Long): IecFirstAuBinding? {
        if(state!=State.AWAITING_AU) return null
        if(facts.sampleIndex!=0L || facts.binding!==occurrence || !facts.admission.matches(facts.payloadSha256,facts.sourcePtsUs)) return null
        return authority.bindFirstAu(facts,generation,expectedFirstSha,nowMs)?.also { first=it; firstFacts=facts; state=State.PREPARING }
    }
    @Synchronized fun prepared(binding: IecFirstAuBinding, facts: IecSourceFacts, nowMs: Long): Boolean {
        if(state!=State.PREPARING || first!==binding || !binding.matches(authority,facts,nowMs)) return false
        state=State.ACTIVE; return true
    }
    @Synchronized fun checkAu(facts: IecSourceFacts): Boolean {
        val origin=firstFacts ?: return false
        if(state!=State.ACTIVE || facts.generation!=generation || facts.codec!=origin.codec || facts.admission!==origin.admission || facts.binding!==occurrence || facts.binding!==origin.binding ||
            facts.occurrenceToken!=origin.occurrenceToken || facts.periodUid!=origin.periodUid || facts.windowSequence!=origin.windowSequence ||
            facts.trackKey!=origin.trackKey || facts.formatRevision!=origin.formatRevision || facts.sampleIndex!=expectedSampleIndex ||
            expectedSampleIndex%1536L!=0L || !facts.admission.matches(facts.payloadSha256,facts.sourcePtsUs)) return false
        val step=expectedSampleIndex/1536L
        if(step>Int.MAX_VALUE-manifestBase) return false
        val expected=authority.expectedContentHash(manifestBase+step.toInt())
        return if(authority.purpose==IecPurpose.PHYSICAL_QUALIFICATION_ATTEMPT) expected!=null && expected==facts.payloadSha256 else true
    }
    @Synchronized fun commitAu(facts: IecSourceFacts): Boolean {
        if(!checkAu(facts) || expectedSampleIndex>Long.MAX_VALUE-1536 ||
            (authority.purpose!=IecPurpose.VIRTUAL_ONLY && burstTickets.size>=2) ||
            !facts.admission.consume(facts.payloadSha256,facts.sourcePtsUs)) return false
        if(authority.purpose!=IecPurpose.VIRTUAL_ONLY) burstTickets.addLast(BurstTicket(facts,manifestBase+(facts.sampleIndex/1536).toInt()))
        expectedSampleIndex+=1536; return true
    }
    /** Only the core physical owner can consume committed admitted-source tickets. */
    @Synchronized internal fun nextBurstTicket(): IecSourceFacts? = burstTickets.firstOrNull()?.facts
    @Synchronized internal fun discardRetiredTickets(oldEpoch: Long): Int {
        if(!retiringForSeek(oldEpoch)) return 0
        val count=burstTickets.size; burstTickets.clear(); return count
    }
    @Synchronized internal fun acknowledgeBurst(facts: IecSourceFacts, token: Long, epoch: Long): Boolean {
        val ticket=burstTickets.firstOrNull() ?: return false
        if(ticket.facts!==facts) return false
        authority.physicalLedger.covered(token,epoch,ticket.ordinal)
        burstTickets.removeFirst(); return true
    }
    @Synchronized internal fun physicalSourceEnded(): Boolean = firstFacts?.admission?.observedEnd()==true && burstTickets.isEmpty()
    /** Only a deliberate Player.seekTo may begin this; replacement/failure calls fail. */
    @Synchronized fun beginSeek(actionId: Long, positionMs: Long, nowMs: Long): Long? {
        if(state!=State.ACTIVE || !authority.valid(nowMs) || generation==Long.MAX_VALUE ||
            (authority.purpose!=IecPurpose.VIRTUAL_ONLY && !authority.physicalLedger.canSeek()) || !authority.claimSeek(actionId,positionMs)) return null
        if(authority.purpose!=IecPurpose.VIRTUAL_ONLY) authority.physicalLedger.seek(actionId)
        expectedFirstSha=authority.seekAuHash(actionId); manifestBase=authority.seekStartIndex(actionId)
        expectedSampleIndex=0; firstFacts=null; occurrence=null
        expectedSeek=positionMs; generation++; first=null; retired=false; sourceAcknowledged=false; state=State.SEEK_RETIRING
        return generation
    }
    @Synchronized fun retirement(epoch: Long, verified: Boolean, nowMs: Long): Boolean {
        if(state!=State.SEEK_RETIRING || epoch!=generation) return false
        if(!verified || !authority.valid(nowMs)) { state=State.TERMINAL; return false }
        retired=true; return advance()
    }
    @Synchronized internal fun physicalRetirement(oldEpoch: Long, nowMs: Long): Boolean {
        if(authority.purpose==IecPurpose.VIRTUAL_ONLY || oldEpoch==Long.MAX_VALUE || generation!=oldEpoch+1) return false
        return retirement(generation,true,nowMs)
    }
    @Synchronized internal fun virtualRetirement(epoch: Long, verified: Boolean, nowMs: Long): Boolean =
        if(authority.purpose==IecPurpose.VIRTUAL_ONLY) retirement(epoch,verified,nowMs) else false
    @Synchronized fun sourceSeekAck(epoch: Long, positionMs: Long, valid: Boolean, nowMs: Long): Boolean {
        if(state!=State.SEEK_RETIRING || epoch!=generation) return false
        if(!valid || positionMs!=expectedSeek || !authority.valid(nowMs)) { state=State.TERMINAL; return false }
        sourceAcknowledged=true; return advance()
    }
    private fun advance(): Boolean {
        if(!retired || !sourceAcknowledged) return false
        expectedSeek=null; state=State.AWAITING_AU; return true
    }
    @Synchronized fun failSeek(epoch: Long) { if(state==State.SEEK_RETIRING && epoch==generation) { first=null; expectedSeek=null; state=State.TERMINAL } }
    @Synchronized fun fail() { first=null; expectedSeek=null; occurrence=null; burstTickets.clear(); state=State.TERMINAL }
    @Synchronized fun close() { first=null; expectedSeek=null; occurrence=null; burstTickets.clear(); state=State.CLOSED }
}
