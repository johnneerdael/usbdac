package dev.usbdac.formats.sid

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import dev.usbdac.sourceio.OwnedLocalInputLease
import java.io.Closeable
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Experimental isolated PSID session; no audio output is opened. */
@OptIn(UnstableApi::class)
public class SidSession private constructor(
    private val worker: ExecutorService,
    private val io: SidNativeIo,
    private val native: SidNativeInput,
    private val roms: SidRomSet?,
) : Closeable {
    private val closed = AtomicBoolean(false)
    private val epoch = AtomicLong(1)
    private val submissionLock = Any()
    private val retirementLock = Any()
    private var retirement: Future<*>? = null

    private fun <T> call(generation: Long = epoch.get(), action: () -> T): T {
        val future = synchronized(submissionLock) {
            if (closed.get()) throw SidException("closed")
            worker.submit(Callable {
                if (closed.get() || generation != epoch.get()) throw SidException("cancelled")
                action()
            })
        }
        return try {
            val result = future.get()
            if (closed.get() || generation != epoch.get()) throw SidException("cancelled")
            result
        } catch (e: ExecutionException) {
            throw SidException(e.cause?.message ?: "native_failure", e.cause)
        } catch (e: InterruptedException) {
            cancel()
            Thread.currentThread().interrupt()
            throw SidException("cancelled", e)
        }
    }

    public fun info(): SidInfo = call {
        val n = native.info()
        val hash = native.hash()
        if (n.size != 9 || hash.size != 32) throw SidException("invalid_descriptor")
        SidInfo(
            n[0].toInt(), n[1].toInt(), n[2].toInt(), n[3], n[4], n[5], n[6], n[7], n[8],
            hash.joinToString("") { "%02x".format(it.toInt() and 255) },
            io.receipt.token, io.receipt.grantOffset, io.receipt.grantLength,
        )
    }

    public fun registers(): ByteArray = call { native.registers() }
    public fun render(frames: Int): ShortArray? = call { native.render(frames) }
    public fun consume(frames: Int) { call { native.consume(frames) } }

    // Admission and forwarding are one critical section. A newer epoch revokes
    // the old result immediately; the single worker retires old work in order.
    private fun requestEpoch(newEpoch: Long) = synchronized(submissionLock) {
        if (closed.get()) throw SidException("closed")
        require(newEpoch > epoch.get()) { "epoch must increase" }
        epoch.set(newEpoch)
        native.requestEpoch(newEpoch)
    }

    public fun select(song: Int, newEpoch: Long) {
        requestEpoch(newEpoch)
        call(newEpoch) { native.select(song, newEpoch) }
    }

    public fun seek(frame: Long, newEpoch: Long) {
        requestEpoch(newEpoch)
        call(newEpoch) { native.seek(frame, newEpoch) }
    }

    public fun cancel() {
        synchronized(submissionLock) {
            epoch.updateAndGet { if (it == Long.MAX_VALUE) it else it + 1 }
        }
        try { io.cancel();roms?.cancel() } finally { native.cancel() }
    }

    private fun beginRetirement(): Future<*> = synchronized(retirementLock) {
            retirement ?: run {
                synchronized(submissionLock) { closed.set(true) }
                val cancellation = runCatching { cancel() }.exceptionOrNull()
                worker.submit {
                    try {
                        native.close()
                        roms?.close()
                        io.owner.close()
                        if (cancellation != null) throw cancellation
                    } finally { worker.shutdown() }
                }.also { retirement = it }
            }
        }
    override fun close() {
        val result = beginRetirement()
        try { result.get(10, TimeUnit.SECONDS) }
        catch (e: TimeoutException) { throw SidException("retirement_unresolved", e) }
        catch (e: ExecutionException) { throw SidException("retirement_failed", e.cause) }
        catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw SidException("retirement_unresolved", e)
        }
    }
    internal fun closeBorrowed() { awaitRetirement(beginRetirement()) }

    public companion object {
        private fun awaitRetirement(future: Future<*>) {
            var interrupted = false
            try { while (true) { try { future.get(); return } catch (_: InterruptedException) { interrupted = true }
                catch (e: ExecutionException) { throw SidException("retirement_failed",e.cause) } } }
            finally { if(interrupted)Thread.currentThread().interrupt() }
        }
        /** Takes ownership of the granted source; call away from the main thread. */
        public fun prepare(owner: OwnedLocalInputLease, plan: SidPlan): SidSession = prepareInternal(owner,plan,null,false)
        public fun prepareWithRoms(owner: OwnedLocalInputLease, plan: SidPlan, roms: SidRomSet): SidSession = prepareInternal(owner,plan,roms,false)
        internal fun prepareBorrowed(owner: OwnedLocalInputLease, plan: SidPlan, roms: SidRomSet? = null): SidSession = prepareInternal(owner,plan,roms,true)
        private fun prepareInternal(owner: OwnedLocalInputLease, plan: SidPlan, roms: SidRomSet?, waitForRetirement: Boolean): SidSession {
            val worker = Executors.newSingleThreadExecutor {
                Thread(it, "usbdac-sid").apply { isDaemon = true }
            }
            val io = try { SidNativeIo(owner) } catch (e: Exception) {
                worker.shutdown()
                roms?.close()
                owner.close()
                throw SidException("source_io", e)
            }
            val future = worker.submit(Callable {
                if(roms==null) SidNativeInput.prepare(io, plan.intervalFrames, plan.callerAttestsRomIndependent)
                else SidNativeInput.prepareWithRoms(io,plan.intervalFrames,roms.readVerified { io.cancelledNative() })
            })
            fun lateRetirement(): Future<*> {
                val result = java.util.concurrent.CompletableFuture<Unit>()
                Thread({
                    try {
                        val input = try { future.get() } catch (_: ExecutionException) { null }
                        worker.submit { input?.close(); roms?.close(); owner.close() }.get()
                        result.complete(Unit)
                    } catch (failure: Throwable) { result.completeExceptionally(failure) }
                    finally { worker.shutdown() }
                }, "usbdac-sid-late-retirement").apply { isDaemon = true; start() }
                return result
            }
            try {
                return SidSession(worker, io, future.get(65, TimeUnit.SECONDS), roms)
            } catch (e: TimeoutException) {
                runCatching { io.cancel() };roms?.cancel()
                val retired = lateRetirement()
                if (waitForRetirement) { awaitRetirement(retired); throw SidException("prepare_timeout", e) }
                throw SidException("retirement_unresolved", e)
            } catch (e: InterruptedException) {
                runCatching { io.cancel() };roms?.cancel()
                val retired = lateRetirement()
                if (waitForRetirement) { try { awaitRetirement(retired) } finally { Thread.currentThread().interrupt() }; throw SidException("cancelled",e) }
                Thread.currentThread().interrupt()
                throw SidException("retirement_unresolved", e)
            } catch (e: Exception) {
                worker.shutdown()
                roms?.close()
                owner.close()
                throw SidException(e.cause?.message ?: "prepare_failed", e.cause ?: e)
            }
        }
    }
}
