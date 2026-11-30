package dev.usbdac.player

/** Serializes per-player output ownership; stale callbacks cannot retire a successor. */
internal class SinkLease {
    private var next = 0L
    private var current: Long? = null
    private var retiring = false
    private var staged = false
    private var liveTracks = 0
    private var ownedResources = 0
    private var nativeOutputIdentity: Any? = null
    private var sinkReset = false
    private var outputRevision = 0L
    private var sinkConsumedBytes = 0L
    private var outputStarted = false
    private var unstartedConsumed = false
    private var protectUnstartedOutput = false
    private var playRequested = false
    private var accountingValid = true
    private val diagnosticEvents = LinkedHashSet<String>()
    private var diagnosticEnabled = false
    /** started records a forwarded sink play call, not presented audio. */
    internal data class OutputSnapshot(val token: Long, val revision: Long, val liveTracks: Int,
        val sinkConsumedBytes: Long, val started: Boolean, val nativeIdentity: Any?)
    @Synchronized fun acquire(): Long? {
        if (current != null) return null
        val token = ++next
        current = token; retiring = false; staged = false; liveTracks = 0; ownedResources = 0; nativeOutputIdentity = null; sinkReset = false
        outputRevision = 0; sinkConsumedBytes = 0; outputStarted = false; unstartedConsumed = false; protectUnstartedOutput = false; playRequested = false; accountingValid = true
        diagnosticEvents.clear()
        diagnosticEnabled = android.util.Log.isLoggable("UsbDacStartGate", android.util.Log.DEBUG)
        return token
    }
    @Synchronized fun reserveStaged(): Long? = acquire()?.also { staged = true }
    @Synchronized fun ownsStaged(token: Long): Boolean = current == token && staged && !retiring
    @Synchronized fun commitStaged(token: Long): Boolean {
        if (!ownsStaged(token)) return false
        staged = false
        return true
    }
    @Synchronized fun mayWrite(token: Long): Boolean = current == token && !retiring && !staged
    @Synchronized fun trackOpened(token: Long) { if (current == token && !retiring) {
        check(!staged) { "A staged PCM lease cannot open a physical track" }
        if (liveTracks == 0) { outputStarted = playRequested; if (outputStarted) unstartedConsumed = false }
        if (liveTracks == Int.MAX_VALUE) { accountingValid = false; return }
        liveTracks++; changedOutput(); diagnosticLocked(token, "track_open", "live=$liveTracks playForwarded=$outputStarted")
        if (outputStarted) diagnosticLocked(token, "owner_play_forwarded", "on_track_open=true")
    } }
    @Synchronized fun beginRetirement(token: Long) { if (current == token) { retiring = true; completeIfRetired() } }
    @Synchronized fun sinkResetCompleted(token: Long) { if (current == token && retiring) { sinkReset = true; completeIfRetired() } }
    @Synchronized fun trackReleased(token: Long) { if (current == token && liveTracks > 0) {
        diagnosticLocked(token, "track_release", "liveBefore=$liveTracks sinkConsumed=$sinkConsumedBytes playForwarded=$outputStarted")
        liveTracks--; if (liveTracks == 0) sinkConsumedBytes = 0; changedOutput(); completeIfRetired()
    } }
    @Synchronized fun playRequested(token: Long) { if (current == token && !retiring && !staged) { playRequested = true; if (liveTracks > 0 || nativeOutputIdentity != null) {
        outputStarted = true; unstartedConsumed = false; diagnosticLocked(token, "owner_play_forwarded", "on_track_open=false")
    } } }
    @Synchronized fun paused(token: Long) { if (current == token) playRequested = false }
    @Synchronized fun sinkConsumed(token: Long, bytes: Int) {
        if (current == token && !retiring && !staged && bytes > 0 && accountingValid) {
            if (!outputStarted) unstartedConsumed = true
            try {
                sinkConsumedBytes = Math.addExact(sinkConsumedBytes, bytes.toLong())
                diagnosticLocked(token, "sink_consumed_first", "bytes=$sinkConsumedBytes playForwarded=$outputStarted")
            } catch (_: ArithmeticException) { accountingValid = false }
        }
    }
    /** The supplied sink has no AudioTrack callbacks; use its actual output identity. */
    @Synchronized fun observeNativeOutput(token: Long, identity: Any) {
        if (current != token || retiring || staged || nativeOutputIdentity === identity) return
        if (nativeOutputIdentity != null) sinkConsumedBytes = 0
        nativeOutputIdentity = identity; changedOutput()
        if (playRequested) { outputStarted = true; unstartedConsumed = false }
        diagnosticLocked(token, "supplied_output_open", "playForwarded=$outputStarted")
    }
    @Synchronized fun flushed(token: Long) { if (current == token && !retiring) {
        sinkConsumedBytes = 0; nativeOutputIdentity = null; unstartedConsumed = false; protectUnstartedOutput = false; outputStarted = playRequested && liveTracks > 0; accountingValid = true; changedOutput()
    } }
    @Synchronized fun protectUnstartedOutput(token: Long, enabled: Boolean) { if (current == token && !retiring) protectUnstartedOutput = enabled }
    @Synchronized fun deferUnstartedDrain(token: Long): Boolean =
        current == token && !retiring && protectUnstartedOutput &&
            (unstartedConsumed || !accountingValid || (sinkConsumedBytes > 0 && !playRequested))
    @Synchronized fun invalidateAccounting(token: Long) { if (current == token) accountingValid = false }
    @Synchronized fun outputSnapshot(token: Long): OutputSnapshot? =
        if (current == token && !retiring && accountingValid) OutputSnapshot(token, outputRevision,
            if (liveTracks > 0) liveTracks else if (nativeOutputIdentity != null) 1 else 0,
            sinkConsumedBytes, outputStarted, nativeOutputIdentity) else null
    /** Empty streams may retire; sink-consumed audio may not retire before play. */
    @Synchronized fun mayRetireNaturally(token: Long): Boolean =
        current == token && !retiring && accountingValid && !unstartedConsumed
    private fun changedOutput() { if (outputRevision == Long.MAX_VALUE) accountingValid = false else outputRevision++ }
    @Synchronized fun diagnostic(token: Long, event: String, detail: String) { if (current == token) diagnosticLocked(token, event, detail) }
    private fun diagnosticLocked(token: Long, event: String, detail: String) {
        if (!diagnosticEnabled) return
        val key = "$outputRevision:$event"
        if (diagnosticEvents.size >= 128 || !diagnosticEvents.add(key)) return
        android.util.Log.d("UsbDacStartGate", "lease=$token outputGeneration=$outputRevision event=$event ${detail.take(256)}")
    }
    @Synchronized fun resourceOpened(token: Long): Boolean {
        if (current != token || retiring || ownedResources == Int.MAX_VALUE) return false
        ownedResources++; return true
    }
    @Synchronized fun resourceReleased(token: Long) { if (current == token && ownedResources > 0) { ownedResources--; completeIfRetired() } }
    @Synchronized fun ownerRetired(token: Long) { if (current == token && retiring) { sinkReset = true; completeIfRetired() } }
    @Synchronized fun isRetired(token: Long): Boolean = current != token
    private fun completeIfRetired() {
        if (retiring && sinkReset && liveTracks == 0 && ownedResources == 0) { current = null; retiring = false; staged = false }
    }
}
