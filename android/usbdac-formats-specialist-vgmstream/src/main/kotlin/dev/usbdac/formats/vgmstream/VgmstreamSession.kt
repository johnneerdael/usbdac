package dev.usbdac.formats.vgmstream

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import java.io.Closeable
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Private pull decoder; owns one worker and never opens an output device. */
@OptIn(UnstableApi::class)
public class VgmstreamSession private constructor(
    private val worker: java.util.concurrent.ExecutorService,
    private val ios: List<VgmstreamNativeIo>,
    private val handle: AtomicLong,
    private val cancelled: AtomicBoolean,
    private val identities: List<VgmstreamSourceIdentity>,
    private val policy: VgmstreamPlan,
) : Closeable {
    private val closed = AtomicBoolean(false)
    private val publicEpoch = AtomicLong(1)
    private var generatedPosition = 0L
    private var invalidSession = false
    private val gate = VgmstreamOperationGate()
    private val submission = Any()
    private val retirementLock = Any()
    private var retirement: Future<*>? = null
    private fun current(): Long = handle.get().takeIf { it != 0L } ?: throw VgmstreamException("closed")
    private fun operationFailure(operation: String, epoch: Long, status: Long): VgmstreamException {
        val source = ios.firstOrNull { it.failure.get() != null }
        return VgmstreamException(source?.failure?.get() ?: "${operation}_$status", memberToken = source?.receipt?.token,
            operation = operation, epoch = epoch, nativeStatus = status)
    }
    private fun <T> call(changeEpoch: Boolean = false, action: (Long, Long) -> T): T {
        val ticket = gate.enter() ?: throw VgmstreamException("busy")
        val (epoch, future) = try {
            synchronized(submission) {
                if (closed.get() || cancelled.get()) throw VgmstreamException("cancelled")
                val epoch = if (changeEpoch) publicEpoch.incrementAndGet() else publicEpoch.get()
                epoch to worker.submit(Callable {
                    try {
                        if (cancelled.get() || epoch != publicEpoch.get()) throw VgmstreamException("cancelled")
                        if (invalidSession) throw VgmstreamException("session_invalid")
                        action(current(), epoch)
                    } finally { ticket.workerFinished() }
                })
            }
        } catch (t: Throwable) { ticket.workerFinished(); ticket.callerFinished(); throw t }
        return try {
            val value = future.get()
            if (cancelled.get() || closed.get() || epoch != publicEpoch.get()) throw VgmstreamException("cancelled")
            value
        } catch (e: ExecutionException) {
            val cause = e.cause
            if (cause is VgmstreamException) throw cause
            throw VgmstreamException("native_failure", cause)
        } catch (e: InterruptedException) {
            cancel(); Thread.currentThread().interrupt(); throw VgmstreamException("cancelled", e)
        } finally { ticket.callerFinished() }
    }
    private fun descriptor(handle: Long, epoch: Long): VgmstreamDescriptor {
        val a = VgmstreamNativeInput.nativeInfo(handle) ?: throw VgmstreamException("descriptor")
        if (a.size != 17 || a[2] !in 1L..8L || a[4] <= 0 || a[6] !in 1L..4L) throw VgmstreamException("descriptor")
        return VgmstreamDescriptor(a[0].toInt(),a[1].toInt(),a[2].toInt(),a[3].toInt(),a[4].toInt(),a[5].toInt(),a[6].toInt(),a[7],a[8].toInt(),a[9].toInt(),a[10],a[11]!=0L,a[12],a[13],a[14],a[15]!=0L,epoch,identities,policy,generatedPosition)
    }
    public fun info(): VgmstreamDescriptor = call { h, epoch -> descriptor(h, epoch) }
    public fun render(frames: Int): VgmstreamBlock = call { h, epoch ->
        require(frames in 1..1024)
        val info = VgmstreamNativeInput.nativeInfo(h) ?: throw VgmstreamException("descriptor")
        if (info.size != 17 || info[2] !in 1L..8L || info[6] !in 1L..4L) throw VgmstreamException("descriptor")
        val output = ByteArray(Math.multiplyExact(frames, Math.multiplyExact(info[2].toInt(), info[6].toInt())))
        val result = VgmstreamNativeInput.nativeRender(h, output, info[16]) ?: throw VgmstreamException("render")
        if (result.size != 5 || result[0] != 0L || result[1] !in 0L..output.size.toLong() ||
            result[2] !in 0L..frames.toLong() || result[1] != result[2] * info[2] * info[6])
            throw operationFailure("render",epoch,result.firstOrNull() ?: -1)
        generatedPosition = Math.addExact(generatedPosition,result[2])
        VgmstreamBlock(output.copyOf(result[1].toInt()), result[2].toInt(), result[3] != 0L, epoch)
    }
    public fun seek(frame: Long): Long = call(true) { h, epoch ->
        val actual = VgmstreamNativeInput.nativeSeek(h, frame)
        if (actual < 0) throw operationFailure("seek",epoch,actual)
        generatedPosition = actual
        actual
    }
    public fun reset(): Unit = call(true) { h, epoch ->
        val status = VgmstreamNativeInput.nativeReset(h); if (status != 0) throw operationFailure("reset",epoch,status.toLong())
        generatedPosition = 0
    }
    public fun select(program: Int): Unit = call(true) { h, epoch ->
        val status = VgmstreamNativeInput.nativeSelect(h, program)
        if (status != 0) { invalidSession = true; throw operationFailure("select",epoch,status.toLong()) }
        generatedPosition = 0
    }
    /** Atomically validate and commit an already copied block to a nonblocking consumer. */
    public fun commit(block: VgmstreamBlock, consumer: (VgmstreamBlock) -> Unit) {
        synchronized(submission) {
            if (closed.get() || cancelled.get() || block.epoch != publicEpoch.get()) throw VgmstreamException("cancelled")
            consumer(block)
        }
    }
    public fun cancel() {
        val first = synchronized(submission) {
            if (!cancelled.compareAndSet(false, true)) false else { publicEpoch.incrementAndGet(); true }
        }
        if (first) {
            Thread({ handle.get().takeIf { it != 0L }?.let { VgmstreamNativeInput.nativeCancel(it) } },
                "usbdac-vgmstream-cancel").apply { isDaemon = true; start() }
            ios.forEach { io -> Thread({ io.cancelNative() }, "usbdac-vgmstream-cancel-source").apply { isDaemon = true; start() } }
        }
    }
    private fun beginRetirement(): Future<*> = synchronized(retirementLock) {
            retirement ?: run {
                closed.set(true); cancel()
                worker.submit {
                    try {
                        handle.getAndSet(0).takeIf { it != 0L }?.let {
                            if (VgmstreamNativeInput.nativeClose(it) != 0) throw VgmstreamException("retirement_failed")
                        }
                        if (ios.any { it.failure.get() == "retirement_failed" }) throw VgmstreamException("retirement_failed")
                    }
                    finally { worker.shutdown() }
                }.also { retirement = it }
            }
        }
    override fun close() {
        val future = beginRetirement()
        try { future.get(10, TimeUnit.SECONDS) }
        catch (e: TimeoutException) { throw VgmstreamException("retirement_unresolved", e) }
        catch (e: ExecutionException) {
            if (e.cause is VgmstreamException) throw e.cause as VgmstreamException
            throw VgmstreamException("retirement_failed", e.cause)
        }
        catch (e: InterruptedException) { Thread.currentThread().interrupt(); throw VgmstreamException("retirement_unresolved", e) }
    }
    /** Routed owners wait for the actual terminal future, not the public deadline. */
    internal fun closeBorrowed() { VgmstreamLateRetirement.awaitCompletion(beginRetirement()) }
    public companion object {
        /** Takes ownership of all distinct capabilities; call off the UI thread. */
        public fun prepare(members: List<VgmstreamMember>, mainName: String, program: Int = 0, plan: VgmstreamPlan = VgmstreamPlan()): VgmstreamSession =
            prepareInternal(members, mainName, program, plan, false)

        /** The routed period must retain its root until failed preparation really retires. */
        internal fun prepareBorrowed(members: List<VgmstreamMember>, mainName: String, program: Int, plan: VgmstreamPlan): VgmstreamSession =
            prepareInternal(members, mainName, program, plan, true)

        private fun prepareInternal(members: List<VgmstreamMember>, mainName: String, program: Int,
                                    plan: VgmstreamPlan, retainRootOnFailure: Boolean): VgmstreamSession {
            require(members.size in 1..16 && members.map { it.name }.distinct().size == members.size)
            require(members.indices.all { i -> members.indices.none { j -> i != j && members[i].owner === members[j].owner } })
            require(members.all { it.name.isNotEmpty() && it.name.length <= 255 && it.offset >= 0 && it.length > 0 &&
                it.offset <= it.owner.grantedLength() && it.length <= it.owner.grantedLength() - it.offset })
            require(members.fold(0L) { sum, member -> Math.addExact(sum, member.length) } <= 64L * 1024 * 1024)
            val ios = try { members.map { VgmstreamNativeIo(it.owner) } }
            catch (t: Throwable) { members.forEach { runCatching { it.owner.close() } }; throw VgmstreamException("source_io", t) }
            val identities = members.zip(ios).map { (m, io) -> VgmstreamSourceIdentity(m.name,io.receipt.token,io.receipt.grantOffset,io.receipt.grantLength,m.offset,m.length,io.receipt.stability) }
            val worker = Executors.newSingleThreadExecutor { task -> Thread(task, "usbdac-vgmstream").apply { isDaemon = true } }
            val handle = AtomicLong(0); val cancelled = AtomicBoolean(false)
            val future = worker.submit(Callable {
                try {
                    val h = VgmstreamNativeInput.nativeCreate(ios.toTypedArray(), members.map { it.name }.toTypedArray(),
                        members.map { it.offset }.toLongArray(), members.map { it.length }.toLongArray(), 1)
                    if (h == 0L) throw VgmstreamException("source_create")
                    handle.set(h)
                    if (cancelled.get()) { VgmstreamNativeInput.nativeCancel(h); throw VgmstreamException("cancelled") }
                    val status = VgmstreamNativeInput.nativeOpen(h, mainName, program, plan.loops, plan.fade, plan.delay, plan.flags)
                    if (status != 0 || cancelled.get()) {
                        val source = ios.firstOrNull { it.failure.get() != null }
                        throw VgmstreamException(source?.failure?.get() ?: "open_$status", memberToken = source?.receipt?.token,
                            operation = "open", epoch = 1, nativeStatus = status.toLong())
                    }
                    VgmstreamSession(worker, ios, handle, cancelled, identities, plan)
                } catch (t: Throwable) {
                    val owned = handle.getAndSet(0)
                    if (owned != 0L) {
                        val retirement = runCatching { VgmstreamNativeInput.nativeClose(owned) }
                        if (retirement.isFailure || retirement.getOrNull() != 0) {
                            retirement.exceptionOrNull()?.let { t.addSuppressed(it) }
                            throw VgmstreamException("retirement_failed", t)
                        }
                    } else {
                        // No native handle was published; nativeCreate has unwound
                        // its source set. Release each local owner once.
                        var cleanupFailure: Throwable? = null
                        ios.forEach { io ->
                            try { io.releaseNative() }
                            catch (failure: Throwable) {
                                if (cleanupFailure == null) cleanupFailure = failure else cleanupFailure?.addSuppressed(failure)
                            }
                        }
                        cleanupFailure?.let { failure -> t.addSuppressed(failure); throw VgmstreamException("retirement_failed", t) }
                    }
                    if (ios.any { it.failure.get() == "retirement_failed" }) throw VgmstreamException("retirement_failed",t)
                    throw t
                }
            })
            try { return future.get(95, TimeUnit.SECONDS) }
            catch (e: TimeoutException) {
                cancelled.set(true)
                Thread({ handle.get().takeIf { it != 0L }?.let { VgmstreamNativeInput.nativeCancel(it) } }).apply { isDaemon = true; start() }
                ios.forEach { io -> Thread({ io.cancelNative() }).apply { isDaemon = true; start() } }
                val retired = VgmstreamLateRetirement.start(future, { it.closeBorrowed() }, { worker.shutdown() })
                if (retainRootOnFailure) { VgmstreamLateRetirement.awaitCompletion(retired); throw VgmstreamException("prepare_timeout", e) }
                throw VgmstreamException("retirement_unresolved", e)
            } catch (e: InterruptedException) {
                cancelled.set(true)
                Thread({ handle.get().takeIf { it != 0L }?.let { VgmstreamNativeInput.nativeCancel(it) } }).apply { isDaemon = true; start() }
                ios.forEach { io -> Thread({ io.cancelNative() }).apply { isDaemon = true; start() } }
                val retired = VgmstreamLateRetirement.start(future, { it.closeBorrowed() }, { worker.shutdown() })
                if (retainRootOnFailure) {
                    try { VgmstreamLateRetirement.awaitCompletion(retired) } finally { Thread.currentThread().interrupt() }
                    throw VgmstreamException("cancelled", e)
                }
                Thread.currentThread().interrupt(); throw VgmstreamException("retirement_unresolved", e)
            } catch (e: ExecutionException) {
                worker.shutdown()
                if (e.cause is VgmstreamException) throw e.cause as VgmstreamException
                throw VgmstreamException("prepare_failed", e.cause)
            }
        }
    }
}
internal class VgmstreamOperationGate {
    private val busy = AtomicBoolean(false)
    fun enter(): Ticket? = if (busy.compareAndSet(false, true)) Ticket(busy) else null
    class Ticket(private val busy: AtomicBoolean) {
        private val worker = AtomicBoolean(false); private val caller = AtomicBoolean(false); private val released = AtomicBoolean(false)
        private fun release() { if (worker.get() && caller.get() && released.compareAndSet(false, true)) busy.set(false) }
        fun workerFinished() { worker.set(true); release() }
        fun callerFinished() { caller.set(true); release() }
    }
}
