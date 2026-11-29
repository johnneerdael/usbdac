package dev.usbdac.player

/** Core-only evidence for exact track/lease/source legs. No component supplies physical facts. */
internal class IecPhysicalLedger(private val auth: IecAuthorization) {
    private data class Leg(val token: Long, val epoch: Long, val openedAt: Long, val sourceOrdinals: java.util.BitSet=java.util.BitSet(),
        var confirmedAt: Long?=null, var drainedAt: Long?=null, var retiredAt: Long?=null,
        var acceptedBytes: Long=0, var discardedTickets: Int=0, var discardedCarrierBytes: Long=0, var seekActionId: Long?=null)
    private val covered=java.util.BitSet()
    private val legs=linkedMapOf<Long,Leg>()
    private val completedActions=mutableSetOf<Long>()
    private var failed=false
    private var delivered=false
    private var result: IecCompletedPhysicalAttempt?=null
    private var listener: ((IecCompletedPhysicalAttempt) -> Unit)?=null
    private fun active(token: Long,epoch: Long)=legs[token]?.takeIf { it.epoch==epoch && it.retiredAt==null }
    @Synchronized fun opened(token: Long, epoch: Long, now: Long): Boolean {
        if(failed || legs.size>=65 || legs.containsKey(token) || legs.values.any { it.retiredAt==null }) { failed=true; return false }
        legs[token]=Leg(token,epoch,now); return true
    }
    @Synchronized fun confirmed(token: Long, epoch: Long, now: Long) {
        val leg=active(token,epoch) ?: return
        if(leg.confirmedAt==null) leg.confirmedAt=now
    }
    @Synchronized fun accepted(token: Long, epoch: Long, bytes: Long) {
        val leg=active(token,epoch) ?: run { failed=true; return }
        if(bytes<0 || leg.acceptedBytes>Long.MAX_VALUE-bytes) failed=true else leg.acceptedBytes+=bytes
    }
    @Synchronized fun failed() { failed=true }
    @Synchronized fun canSeek() = !failed && !delivered
    @Synchronized fun seek(actionId: Long) {
        val leg=legs.values.lastOrNull { it.retiredAt==null } ?: run { failed=true; return }
        if(leg.seekActionId!=null || actionId in completedActions) { failed=true; return }
        leg.drainedAt=null; leg.seekActionId=actionId
    }
    @Synchronized fun covered(token: Long, epoch: Long, ordinal: Int) {
        val leg=active(token,epoch)
        if(auth.purpose==IecPurpose.CONFIRMED_PLAYBACK) { if(leg==null) failed=true; return }
        if(leg==null || ordinal<0 || leg.sourceOrdinals[ordinal]) { failed=true; return }
        if(ordinal>=auth.request.contentAuSha256.size) { failed=true; return }
        covered.set(ordinal); leg.sourceOrdinals.set(ordinal)
    }
    @Synchronized fun discardCarrier(token: Long, epoch: Long, discardedTickets: Int, acceptedCurrentPrefix: Int) {
        val leg=active(token,epoch) ?: return
        if(leg.seekActionId==null) return
        if(discardedTickets<0) { failed=true; return }
        leg.discardedTickets=discardedTickets
        val burstSize=if(auth.codec==IecCodec.AC3) 6144L else 24576L
        val total=leg.discardedTickets*burstSize
        if(acceptedCurrentPrefix<0 || acceptedCurrentPrefix>total) failed=true else leg.discardedCarrierBytes=total-acceptedCurrentPrefix
    }
    @Synchronized fun drained(token: Long, epoch: Long, sourceEnd: Boolean, now: Long) {
        val leg=active(token,epoch) ?: return
        if(leg.drainedAt==null && auth.purpose==IecPurpose.PHYSICAL_QUALIFICATION_ATTEMPT && sourceEnd && auth.valid(now) &&
            leg.confirmedAt!=null && leg.acceptedBytes>0 && covered.cardinality()==auth.request.contentAuSha256.size &&
            auth.request.requiredSeekActionIds.all { it in completedActions } && auth.submittedBytes()>0 && auth.submittedBursts()>0) leg.drainedAt=now
    }
    @Synchronized fun retired(token: Long, epoch: Long, now: Long) {
        val leg=active(token,epoch) ?: return
        leg.retiredAt=now
        leg.seekActionId?.let { completedActions.add(it) }
        val drained=leg.drainedAt ?: return
        val confirmed=leg.confirmedAt ?: return
        if(now<drained || now-drained>5000 || delivered || failed || legs.values.any { it.retiredAt==null } || !auth.claimTerminalCompletion()) return
        delivered=true
        val r=auth.request
        val manifest=java.security.MessageDigest.getInstance("SHA-256").digest(r.contentAuSha256.joinToString("\n").toByteArray(Charsets.US_ASCII))
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        fun intervals(bits: java.util.BitSet): List<IecSourceOrdinalInterval> {
            val values=mutableListOf<IecSourceOrdinalInterval>(); var first=bits.nextSetBit(0)
            while(first>=0) { val end=bits.nextClearBit(first)-1; values+=IecSourceOrdinalInterval(first,end); first=bits.nextSetBit(end+1) }
            return java.util.Collections.unmodifiableList(values)
        }
        val evidence=legs.values.map { item -> IecPhysicalLegEvidence(item.token,item.epoch,item.openedAt,item.confirmedAt,item.drainedAt,
            requireNotNull(item.retiredAt),item.acceptedBytes,item.discardedTickets,item.discardedCarrierBytes,item.seekActionId,intervals(item.sourceOrdinals)) }
        val value=IecCompletedPhysicalAttempt(r.actionId,r.planId,r.contentId,requireNotNull(r.stableRoute),r.codec,r.carrier,r.attributes,
            auth.issuedAtMs,now,auth.submittedBytes(),auth.submittedBursts(),requireNotNull(r.attachment),r.routeGeneration,
            token,confirmed,drained,covered.cardinality(),manifest,
            if(android.os.Build.VERSION.SDK_INT>=36) "public_full_endpoint_set" else "singular_mirroring_unknown",
            java.util.Collections.unmodifiableList(evidence),java.util.Collections.unmodifiableSet(completedActions.toSet()))
        result=value; listener?.invoke(value)
    }
    @Synchronized fun onCompletion(callback: (IecCompletedPhysicalAttempt) -> Unit) { listener=callback; result?.let(callback) }
}
