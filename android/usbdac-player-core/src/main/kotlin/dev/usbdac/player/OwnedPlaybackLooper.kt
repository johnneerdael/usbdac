package dev.usbdac.player

import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Keeps Media3's playback Looper alive until all other instance receipts are settled. */
internal class OwnedPlaybackLooper(private val registry: PlaybackRetirementRegistry, private val thread: HandlerThread) {
    private val ticket = registry.register("PLAYBACK_LOOP")
    private val stopping = AtomicBoolean(false)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val looper: Looper
    init { check(thread.isAlive); looper = checkNotNull(thread.looper) }
    fun stopAfterParticipants() {
        ticket.releaseRequested()
        scope.launch {
            registry.snapshots.collect { snapshot ->
                if (!snapshot.admissionSealed || stopping.get()) return@collect
                val others = snapshot.participants.filter { it.kind != "PLAYBACK_LOOP" }
                if (others.any { it.loopPending }) return@collect
                if (!stopping.compareAndSet(false, true)) return@collect
                val posted = Handler(looper).post {
                    thread.quitSafely()
                    try {
                        joiner.execute {
                            try { thread.join(); if (!thread.isAlive) ticket.quiescent() else ticket.unknown("playback thread still alive") }
                            catch (_: InterruptedException) { Thread.currentThread().interrupt(); ticket.unknown("playback thread join interrupted") }
                            finally { scope.cancel() }
                        }
                    } catch (_: java.util.concurrent.RejectedExecutionException) {
                        ticket.unknown("playback join queue full"); scope.cancel()
                    }
                }
                if (!posted) { ticket.unknown("playback Looper barrier rejected"); scope.cancel() }
            }
        }
    }
    companion object {
        private val joiner = ThreadPoolExecutor(2, 2, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(256),
            { task -> Thread(task, "usbdac-playback-join").apply { isDaemon = true } })
    }
}

/** Runtime owns normal command admission/callback delivery; terminal/cleanup callbacks are tracked separately in Rust. */
interface PlaybackCommandRetirementAuthority {
    /** Already started and initialized off the application/playback Loopers. */
    fun readyPlaybackThread(): HandlerThread
    fun bindCommandTicket(ticket: PlaybackRetirementTicket)
    fun closeCommandAdmission()
}
