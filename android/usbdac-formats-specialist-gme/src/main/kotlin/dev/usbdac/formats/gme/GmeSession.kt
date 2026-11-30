package dev.usbdac.formats.gme

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import dev.usbdac.sourceio.OwnedLocalInputLease
import java.io.Closeable
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal data class GmeTermination(
    val automatic: Boolean, val ceiling: Long, val generated: Long, val consumed: Long,
    val observationStart: Long?, val observationEnd: Long?, val endpoint: Long?, val reason: Int,
)
internal data class GmeRenderResult(val samples: ShortArray?, val termination: GmeTermination)

/** Owns one source and one serial emulator worker. No audio device is opened. */
@OptIn(UnstableApi::class)
public class GmeSession private constructor(
    private val worker: ExecutorService, private val io: GmeNativeIo, private val input: GmeNativeInput,
) : Closeable {
    private val closed = AtomicBoolean(false)
    private val operationGate = GmeOperationGate()
    private val epoch = AtomicLong(0)
    private val submissionLock = Any()
    private val retirementLock = Any()
    private var retirement: Future<*>? = null
    private fun <T> call(newEpoch: Long? = null, action: () -> T): T {
        val ticket = operationGate.enter() ?: throw GmeException("busy")
        val (generation, future) = try {
            synchronized(submissionLock) {
                if (closed.get()) throw GmeException("closed")
                if (newEpoch != null) {
                    require(newEpoch > epoch.get()) { "epoch must increase" }
                    epoch.set(newEpoch)
                }
                val generation = epoch.get()
                generation to worker.submit(Callable {
                    try {
                        if (generation != epoch.get()) throw GmeException("cancelled")
                        action()
                    } finally { ticket.workerFinished() }
                })
            }
        } catch (error: Throwable) {
            ticket.workerFinished(); ticket.callerFinished()
            throw error
        }
        return try {
            val result = future.get()
            if (closed.get() || generation != epoch.get()) throw GmeException("cancelled")
            result
        }
        catch (e: ExecutionException) { throw GmeException(e.cause?.message ?: "native_failure", e.cause) }
        catch (e: java.util.concurrent.RejectedExecutionException) { throw GmeException("closed", e) }
        catch (e: InterruptedException) { runCatching { cancel() }; Thread.currentThread().interrupt(); throw GmeException("cancelled", e) }
        finally { ticket.callerFinished() }
    }
    public fun info(): GmeInfo = call {
        val n = input.info(); val h = input.hashes(); val text = input.metadata()
        if (n.size != 17 || h.size != 64 || text.size != 8) throw GmeException("invalid_descriptor")
        fun hash(from: Int): String = h.sliceArray(from until from + 32).joinToString("") { "%02x".format(it.toInt() and 255) }
        GmeInfo(n[0].toInt(),n[1].toInt(),n[2].toInt(),n[3],n[4],n[5],n[6],n[7]!=0L,n[8]!=0L,
            n[9].toInt(),n[10].toInt(),n[11].toInt(),n[12].toInt(),text[0],text[1],text[2],text[3],text[4],text[5],text[6],hash(0),hash(32),
            n[13]!=0L,n[14]!=0L,Double.fromBits(n[15]),Double.fromBits(n[16]),
            io.receipt.token,io.receipt.grantOffset,io.receipt.grantLength)
    }
    private fun bytesHex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun table(): GmeProgramTable {
        val values = input.programTable(); val identity = input.programIdentity(); val auth = input.programAuth()
        if(values.size != 6 || values[0] != 1L || identity.size != 128 || auth.size != 4 ||
            values[2] !in 1L..4096L || values[3] !in 1L..256L || values[4] !in 0L until values[3] || values[5] !in 0L..4L) throw GmeException("invalid_descriptor")
        val profile = when(values[1]) {
            1L -> GmeSourceProfile.VGM_PSG; 2L -> GmeSourceProfile.NSF1_NTSC_APU; 3L -> GmeSourceProfile.NSFE_NTSC_APU
            4L -> GmeSourceProfile.SPC; 5L -> GmeSourceProfile.GBS; 6L -> GmeSourceProfile.HES
            7L -> GmeSourceProfile.AY; 8L -> GmeSourceProfile.KSS; 9L -> GmeSourceProfile.SAP
            10L -> GmeSourceProfile.VGM_YM2612
            else -> throw GmeException("invalid_descriptor")
        }
        return GmeProgramTable(profile,values[2].toInt(),values[3].toInt(),values[4].toInt(),bytesHex(identity.copyOfRange(0,32)),identity.copyOfRange(32,128),auth.take(values[5].toInt()))
    }
    /** Immutable header and count; fetch each logical program on demand. */
    public fun programs(): GmeProgramTable = call { table() }
    private fun programInfo(logical: Int): GmeProgramInfo {
        val table = table(); if(logical !in 0 until table.logicalCount) throw GmeException("invalid_subsong")
        val values=input.program(logical);if(values.size!=6 || values[0]!=logical.toLong() || values[1] !in 0L until table.physicalCount.toLong() || values[2]!=table.defaultPhysical.toLong() || values[4] !in 0L..1L || values[5] !in 0L..1L) throw GmeException("invalid_descriptor")
        val label=input.programLabel(logical);val hashes=input.hashes();val settings=input.info();if(hashes.size!=64 || settings.size!=17)throw GmeException("invalid_descriptor")
        return GmeProgramInfo(logical,values[1].toInt(),table.defaultPhysical,if(values[5]==1L)values[3].toInt() else null,
            if(values[4]==1L)label else null,"gme-0.6.5:nuked:${io.receipt.token.length}:${io.receipt.token}:${io.receipt.grantOffset}:${io.receipt.grantLength}:${bytesHex(hashes)}:${table.mapSha256}:$logical:${values[1]}:interval${settings[5]}:48k:stereo:eq0,90:accuracy1:depth0:no-fade:fixed:q1024:v1",
            table.profile,bytesHex(hashes.copyOfRange(0,32)),table.mapSha256)
    }
    public fun program(logical: Int): GmeProgramInfo = call { programInfo(logical) }
    public fun selectedProgramInfo(): GmeProgramInfo = call {
        val info=input.info();if(info.size!=17)throw GmeException("invalid_descriptor")
        if(info[13]!=1L)throw GmeException("invalid_argument")
        programInfo(info[1].toInt())
    }
    public fun select(program: Int, epoch: Long) {
        val count=programs().logicalCount
        if(program !in 0 until count)throw GmeException("invalid_subsong")
        call(epoch) { input.select(program, epoch) }
    }
    public fun render(frames: Int): ShortArray? = call { input.render(frames) }
    private fun termination(): GmeTermination {
        val values = input.termination()
        if (values.size != 11 || values[0] != 1L || values[1] !in 0L..1L || values[2] != 1024L || values[10] !in 0L..1L ||
            values[3] !in 0L..2L || values[4] <= 0 || values[5] !in 0..values[4] || values[6] !in 0..values[4] ||
            (values[6] > values[5] && values[10] != 1L))
            throw GmeException("invalid_descriptor")
        val start = values[7].takeIf { it >= 0 }
        val end = values[8].takeIf { it >= 0 }
        val endpoint = values[9].takeIf { it >= 0 }
        if ((start == null) != (end == null) || (start != null && (end!! <= start || end > values[4] || (end > values[5] && values[10] != 1L))) ||
            (values[3] == 0L) != (endpoint == null) || (endpoint != null && (endpoint > values[4] || endpoint < values[6])) ||
            (values[10] == 1L && (endpoint == null || endpoint != values[6])) ||
            (values[3] == 1L && endpoint != values[4]) ||
            (values[3] == 2L && (values[1] != 1L || endpoint != end))) throw GmeException("invalid_descriptor")
        return GmeTermination(values[1] == 1L, values[4], values[5], values[6], start, end, endpoint, values[3].toInt())
    }
    internal fun configureTermination(automatic: Boolean, ceiling: Long) = call { input.configureTermination(automatic, ceiling) }
    internal fun renderWithTermination(frames: Int): GmeRenderResult = call {
        val samples = input.render(frames)
        GmeRenderResult(samples, termination())
    }
    internal fun seekWithTermination(frame: Long, epoch: Long): GmeTermination = call(epoch) {
        input.seek(frame, epoch)
        termination()
    }
    public fun consume(frames: Int) { call { input.consume(frames) } }
    public fun seek(frame: Long, epoch: Long) { call(epoch) { input.seek(frame, epoch) } }
    public fun cancel() {
        synchronized(submissionLock) { epoch.updateAndGet { if (it == Long.MAX_VALUE) it else it + 1 } }
        try { io.cancel() } finally { input.cancel() }
    }
    private fun beginRetirement(): Future<*> = synchronized(retirementLock) {
            retirement ?: run {
                closed.set(true)
                val cancellation = runCatching { cancel() }.exceptionOrNull()
                worker.submit {
                    try {
                        input.close()
                        io.owner.close()
                        if (cancellation != null) throw cancellation
                    } finally { worker.shutdown() }
                }.also { retirement = it }
            }
        }
    override fun close() {
        val retired = beginRetirement()
        try { retired.get(10, TimeUnit.SECONDS) }
        catch (e: TimeoutException) { throw GmeException("retirement_unresolved", e) }
        catch (e: ExecutionException) { throw GmeException("retirement_failed", e.cause) }
        catch (e: InterruptedException) { Thread.currentThread().interrupt(); throw GmeException("retirement_unresolved", e) }
    }
    /** Preserve the borrowed root until the worker's actual terminal outcome. */
    internal fun closeBorrowed() { awaitRetirement(beginRetirement()) }
    public companion object {
        private fun awaitRetirement(future: Future<*>) {
            var interrupted = false
            try { while (true) { try { future.get(); return } catch (_: InterruptedException) { interrupted = true }
                catch (e: ExecutionException) { throw GmeException("retirement_failed",e.cause) } } }
            finally { if(interrupted)Thread.currentThread().interrupt() }
        }
        /** Takes ownership of the granted lease; call off the main thread. */
        public fun prepare(owner: OwnedLocalInputLease, plan: GmePlan): GmeSession = prepareInternal(owner,plan,false)
        internal fun prepareBorrowed(owner: OwnedLocalInputLease, plan: GmePlan): GmeSession = prepareInternal(owner,plan,true)
        private fun prepareInternal(owner: OwnedLocalInputLease, plan: GmePlan, waitForRetirement: Boolean): GmeSession {
            val worker = Executors.newSingleThreadExecutor { task -> Thread(task, "usbdac-gme").apply { isDaemon = true } }
            val io = try { GmeNativeIo(owner) } catch (e: Exception) {
                worker.shutdown()
                val closeFailure = runCatching { owner.close() }.exceptionOrNull()
                if (closeFailure != null) throw GmeException("retirement_failed", closeFailure).also { it.addSuppressed(e) }
                throw GmeException("source_io", e)
            }
            val future = worker.submit(Callable { GmeNativeInput.prepare(io, plan.intervalFrames) })
            fun lateRetirement(): Future<*> {
                val result = java.util.concurrent.CompletableFuture<Unit>()
                Thread({
                    try {
                        val input = try { future.get() } catch (_: ExecutionException) { null }
                        worker.submit { input?.close(); owner.close() }.get()
                        result.complete(Unit)
                    } catch (failure: Throwable) { result.completeExceptionally(failure) }
                    finally { worker.shutdown() }
                }, "usbdac-gme-late-retirement").apply { isDaemon = true; start() }
                return result
            }
            try {
                val input = future.get(95, TimeUnit.SECONDS)
                return GmeSession(worker, io, input)
            } catch (e: TimeoutException) {
                runCatching { io.cancel() }
                val retired = lateRetirement()
                if (waitForRetirement) { awaitRetirement(retired); throw GmeException("prepare_timeout", e) }
                throw GmeException("retirement_unresolved", e)
            } catch (e: InterruptedException) {
                runCatching { io.cancel() }
                val retired = lateRetirement()
                if (waitForRetirement) { try { awaitRetirement(retired) } finally { Thread.currentThread().interrupt() }; throw GmeException("cancelled",e) }
                Thread.currentThread().interrupt()
                throw GmeException("retirement_unresolved", e)
            } catch (e: Exception) {
                worker.shutdown()
                val closeFailure = runCatching { owner.close() }.exceptionOrNull()
                if (closeFailure != null) throw GmeException("retirement_failed", closeFailure).also { it.addSuppressed(e) }
                throw GmeException(e.cause?.message ?: "prepare_failed", e.cause ?: e)
            }
        }
    }
}

/** A caller and worker jointly retire one admitted operation exactly once. */
internal class GmeOperationGate {
    private val busy = AtomicBoolean(false)
    fun enter(): Ticket? = if (busy.compareAndSet(false, true)) Ticket(busy) else null
    class Ticket(private val busy: AtomicBoolean) {
        private val finished = AtomicBoolean(false)
        private val delivered = AtomicBoolean(false)
        private val released = AtomicBoolean(false)
        private fun releaseIfDone() {
            if (finished.get() && delivered.get() && released.compareAndSet(false, true)) busy.set(false)
        }
        fun workerFinished() { finished.set(true); releaseIfDone() }
        fun callerFinished() { delivered.set(true); releaseIfDone() }
    }
}
