package dev.usbdac.player

import androidx.media3.common.C
import java.nio.ByteBuffer

/** Pure decision helper shared by stock digital and the core-owned IEC output. */
class GuardedRouteState<E, F>(private val expected: E, private val strict: Boolean,
    private val currentGeneration: () -> Long, private val generation: Long,
    private val invalidated: F, private val mismatch: F, private val unverified: F,
    private val deadlineMs: Long = 200) {
    enum class Decision { ALLOW, WAIT, FAIL }
    var failure: F? = null; private set
    var confirmedAtMs: Long? = null; private set
    var invalidatedAtMs: Long? = null; private set
    var acceptedBytes = 0L; private set
    private var startedAt: Long? = null
    private var playing = false
    private var confirmed = false
    @Synchronized fun play(now: Long) { if(failure==null) { playing=true; startedAt=now; confirmed=false } }
    @Synchronized fun pause() { playing=false; startedAt=null; confirmed=false }
    @Synchronized fun fail(reason: F, now: Long) { if(failure==null) { failure=reason; invalidatedAtMs=now } }
    @Synchronized fun check(observed: E?, now: Long): Decision {
        if(failure!=null) return Decision.FAIL
        if(currentGeneration()!=generation) { fail(invalidated,now); return Decision.FAIL }
        if(strict && observed!=null && observed!=expected) { fail(mismatch,now); return Decision.FAIL }
        if(!playing) return Decision.WAIT
        if(!strict) return Decision.ALLOW
        if(!confirmed && startedAt?.let { now-it>=deadlineMs }==true) { fail(unverified,now); return Decision.FAIL }
        if(observed==expected) { confirmed=true; confirmedAtMs=now; return Decision.ALLOW }
        if(observed!=null || confirmed) { fail(mismatch,now); return Decision.FAIL }
        return Decision.WAIT
    }
    @Synchronized fun isConfirmed() = confirmed && playing && failure==null
    @Synchronized fun accepted(bytes: Int) { require(bytes>=0); acceptedBytes+=bytes }
}

/** Identity and timestamp retention across WAIT, partial write and stock PCM drain. */
class GuardedPendingPayload(private val allowInitialDrainMarker: Boolean = false) {
    private var pending: ByteBuffer?=null
    private var units=0
    private var pts=0L
    fun resolvePts(buffer: ByteBuffer, accessUnits: Int, timestampUs: Long): Long? {
        if(pending==null) return if(timestampUs==C.TIME_END_OF_SOURCE && !allowInitialDrainMarker) null else timestampUs
        if(pending!==buffer || units!=accessUnits) return null
        return if(timestampUs==pts || timestampUs==C.TIME_END_OF_SOURCE) pts else null
    }
    fun remember(buffer: ByteBuffer, accessUnits: Int, timestampUs: Long) { pending=buffer; units=accessUnits; pts=timestampUs }
    fun clear() { pending=null }
}
