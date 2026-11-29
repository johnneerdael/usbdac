package dev.usbdac.formats.fluidsynth

import android.app.ActivityManager
import android.content.Context
import java.io.File
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

internal class WorkerAdmission {
    private val occupied = AtomicBoolean(false)
    fun tryAcquire(): Boolean = occupied.compareAndSet(false, true)
    fun release() { occupied.set(false) }
}

internal class PreparationState {
    private val result = CompletableFuture<Unit>()
    fun view(): CompletionStage<Unit> = result.thenApply { it }
    fun isReady(): Boolean = result.isDone && !result.isCompletedExceptionally && !result.isCancelled
    fun finish(outcome: Result<Unit>) { outcome.fold({ result.complete(Unit) }, { result.completeExceptionally(it) }) }
}

internal fun copyBoundedMidi(bytes: ByteArray): ByteArray {
    require(bytes.size <= 1048576)
    return bytes.copyOf()
}

/** Isolated source worker; no output device, media clock, arbitrary seek or registry. */
class FluidSynthSession(private val context: Context, midi: ByteArray) {
    companion object { private val residency = AtomicBoolean(false) }
    val descriptor = FluidSynthDescriptor()
    private val score = copyBoundedMidi(midi)
    @Volatile private var workerThread: Thread? = null
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "usbdac-fluid-worker").also { workerThread = it }
    }
    // At most preparation and one admitted operation can await delivery here.
    private val deliveries = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(2), { runnable -> Thread(runnable, "usbdac-fluid-delivery").apply { isDaemon = true } })
    private val guard = Any()
    @Volatile private var cancelled = false
    @Volatile private var paused = false
    private var handle = 0L // guard protects cancellation against native handle destruction
    private var font: BundledSoundFont? = null // worker-owned
    private var ownsPermit = false // worker-owned
    private var retired = false // guard-protected
    private var closing = false // guard-protected
    private var closeFuture: Future<Boolean>? = null // guard-protected
    private val admission = WorkerAdmission()
    private var rootCloseAttempted = false // worker-owned
    @Volatile var retirement: FluidSynthRetirement? = null
        private set
    private var generation = 1L // guard-protected
    private var nextBlock = 0L // guard-protected
    private var activeBlock = 0L // guard-protected
    private val preparation = PreparationState()
    val prepared: CompletionStage<Unit> get() = preparation.view()

    init {
        executor.execute {
            val outcome = runCatching { prepareOnWorker() }
            deliveries.execute {
                preparation.finish(outcome)
                if (synchronized(guard) { retired }) { executor.shutdown(); deliveries.shutdown() }
            }
        }
    }
    private fun checkActive() { if (cancelled) throw FluidSynthFailure.Cancelled() }
    private fun admitMemory() {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memory = ActivityManager.MemoryInfo().also(manager::getMemoryInfo)
        val rssKb = File("/proc/self/status").useLines { lines ->
            lines.firstOrNull { it.startsWith("VmRSS:") }?.split(Regex("\\s+"))?.getOrNull(1)?.toLongOrNull()
        } ?: throw FluidSynthFailure.ResourceLimit()
        if (memory.lowMemory || memory.availMem < 1024L * 1024 * 1024 || rssKb > 256L * 1024) throw FluidSynthFailure.ResourceLimit()
    }
    private fun prepareOnWorker() {
        checkActive()
        if (!residency.compareAndSet(false, true)) throw FluidSynthFailure.ResourceBusy()
        ownsPermit = true
        try {
            admitMemory()
            checkActive()
            val native = FluidSynthNativeInput.newContext()
            if (native == -1L) throw FluidSynthFailure.ResourceBusy()
            if (native == 0L) throw FluidSynthFailure.Native()
            synchronized(guard) {
                handle = native
                if (cancelled) FluidSynthNativeInput.cancel(native)
            }
            checkActive()
            val lease = BundledSoundFont.open(context) { cancelled }
            font = lease
            lease.verify { cancelled }
            checkActive()
            val status = FluidSynthNativeInput.prepare(native, lease.fd, lease.base, lease.length, lease.identity, score, lease.generation)
            if (status != 1) {
                checkActive()
                if (status == -2) throw FluidSynthFailure.UnsupportedSource()
                if (FluidSynthNativeInput.resourceLimit(native)) throw FluidSynthFailure.ResourceLimit()
                throw FluidSynthFailure.Native()
            }
            checkActive()
        } catch (error: Throwable) {
            cancel()
            retireOnWorker()
            throw error
        }
    }
    private fun <T> command(block: () -> T): CompletableFuture<T> {
        val result = CompletableFuture<T>()
        synchronized(guard) {
            if (closing || retired || cancelled || !preparation.isReady() || !admission.tryAcquire()) {
                result.completeExceptionally(IllegalStateException("Session is unavailable or an operation is outstanding"))
                return result
            }
            executor.execute {
                val outcome = runCatching { block() }
                deliveries.execute {
                    // This short transition ends operation admission. Completion and
                    // arbitrary consumer continuations run without the ownership lock.
                    synchronized(guard) { admission.release() }
                    outcome.fold({ result.complete(it) }, { result.completeExceptionally(it) })
                }
            }
        }
        return result
    }
    /** A block is published when its identity is installed under guard. Cancellation
     * after that point invalidates it even if its future is delivered later. */
    fun pull(): CompletableFuture<FluidSynthBlock> = command {
        checkActive()
        if (paused) throw IllegalStateException("Session is paused")
        val native = synchronized(guard) {
            if (activeBlock != 0L) throw IllegalStateException("A block is already outstanding")
            handle
        }
        if (native == 0L) throw FluidSynthFailure.Native()
        val data = FluidSynthNativeInput.pull(native) ?: run {
            if (FluidSynthNativeInput.resourceLimit(native)) throw FluidSynthFailure.ResourceLimit()
            throw FluidSynthFailure.Native()
        }
        synchronized(guard) {
            if (cancelled || paused) throw FluidSynthFailure.Cancelled()
            if (data.isEmpty()) activeBlock = 0
            else { nextBlock = Math.addExact(nextBlock, 1); activeBlock = nextBlock }
            FluidSynthBlock(data, generation, activeBlock, this)
        }
    }
    internal fun isCurrent(block: FluidSynthBlock): Boolean = synchronized(guard) {
        block.owner === this && !cancelled && !paused && !retired &&
            block.generation == generation && block.identity == activeBlock
    }
    /** Acceptance linearizes under guard at the native ack; later cancellation
     * invalidates the token but does not undo frames already accepted. */
    fun acknowledge(block: FluidSynthBlock, frames: Int): CompletableFuture<Long> = command {
        synchronized(guard) {
            if (block.owner !== this || cancelled || paused || block.generation != generation || block.identity != activeBlock)
                throw FluidSynthFailure.Cancelled()
            val native = handle
            if (native == 0L || !FluidSynthNativeInput.ack(native, frames)) throw FluidSynthFailure.Native()
            activeBlock = 0
            FluidSynthNativeInput.emitted(native)
        }
    }
    fun timeline(): CompletableFuture<FluidSynthTimeline> = command {
        val values = FluidSynthNativeInput.timeline(synchronized(guard) { handle }) ?: throw FluidSynthFailure.Native()
        if (values.size != 4) throw FluidSynthFailure.Native()
        FluidSynthTimeline(values[0], values[1], values[2], values[3])
    }
    fun seekSupported(): Boolean = false
    fun setPaused(value: Boolean) { synchronized(guard) { paused = value } }
    fun cancel() {
        if (cancelled) return
        synchronized(guard) {
            if (!cancelled) {
                cancelled = true
                generation++
                activeBlock = 0
                if (handle != 0L) FluidSynthNativeInput.cancel(handle)
            }
        }
    }
    private fun retireOnWorker(): Boolean {
        // The worker is sole owner of destruction. Cancellation precedes this
        // call, so no other thread can enter native with this handle.
        val native = synchronized(guard) { if (retired) return true; handle }
        if (native != 0L && !FluidSynthNativeInput.retire(native)) return false
        if (native != 0L && retirement == null) {
            val values = FluidSynthNativeInput.retirementInfo(native) ?: return false
            if (values.size != 3) return false
            retirement = FluidSynthRetirement(values[0], values[1].toInt(), values[2] == 1L)
        }
        if (font != null) {
            if (rootCloseAttempted) return false
            rootCloseAttempted = true
            try { font?.close() } catch (_: Exception) { return false }
            font = null
        }
        synchronized(guard) {
            if (native != 0L && !FluidSynthNativeInput.releaseContext(native)) return false
            handle = 0
            if (ownsPermit) { ownsPermit = false; residency.set(false) }
            retired = true
        }
        return true
    }

    private fun requestClose(): Future<Boolean>? {
        cancel()
        synchronized(guard) {
            if (retired) return null
            val existing = closeFuture
            if (existing != null && !existing.isDone) return existing
            else {
                closing = true
                val future = executor.submit<Boolean> {
                    val success = retireOnWorker()
                    synchronized(guard) { closing = false }
                    if (success) { executor.shutdown(); deliveries.shutdown() }
                    success
                }
                closeFuture = future
                return future
            }
        }
    }

    /** A timeout reports unresolved; the queued worker still owns the lease and permit. */
    fun close(timeoutMillis: Long = 5000): FluidSynthCloseResult {
        val future = requestClose() ?: return FluidSynthCloseResult.RETIRED
        if (Thread.currentThread() === workerThread) return FluidSynthCloseResult.UNRESOLVED
        return try {
            if (future.get(timeoutMillis, TimeUnit.MILLISECONDS)) FluidSynthCloseResult.RETIRED else FluidSynthCloseResult.UNRESOLVED
        } catch (_: TimeoutException) { FluidSynthCloseResult.UNRESOLVED }
        catch (_: Exception) { FluidSynthCloseResult.UNRESOLVED }
    }
    /** The routed owner waits for the actual native/asset retirement result. */
    internal fun closeBorrowed(): Boolean {
        val future=requestClose() ?: return true
        if(Thread.currentThread()===workerThread) return false
        var interrupted=false
        try { while(true) { try { return future.get() } catch(_:InterruptedException){interrupted=true} } }
        catch (_:Exception){return false}
        finally { if(interrupted)Thread.currentThread().interrupt() }
    }
}
