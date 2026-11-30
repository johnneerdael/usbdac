package dev.usbdac.formats.archive.dsf

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import dev.usbdac.sourceio.OwnedLocalInputLease
import java.io.Closeable

/** Isolated source adapter; registration and renderer wiring are separate. */
@OptIn(UnstableApi::class)
internal class DsfBackend private constructor(private val input: DsfNativeInput) : Closeable {
    val descriptor = input.descriptor()
    private var generation = 1L
    private var nextBit = 0L
    private var activated = false
    private var closed = false

    @Synchronized fun next(): DsfBlock? {
        check(!closed)
        if (!activated) throw DsfException("worker_not_activated")
        val block = input.next() ?: run {
            if (nextBit != descriptor.validBitsPerLane) throw DsfException("truncated")
            return null
        }
        if (block.firstSourceBit != nextBit || block.validBitsPerLane > descriptor.validBitsPerLane - nextBit)
            throw DsfException("invalid_block")
        val bytesPerLane = Math.addExact(Math.addExact(block.firstBitInByte.toLong(), block.validBitsPerLane), 7L) / 8
        val bytes = Math.multiplyExact(bytesPerLane, descriptor.channels.toLong())
        if (block.generation != generation || block.firstSourceBit != nextBit ||
            block.firstBitInByte != (nextBit % 8).toInt() ||
            bytes != block.msbInterleaved.remaining().toLong()) throw DsfException("invalid_block")
        nextBit = Math.addExact(nextBit, block.validBitsPerLane)
        return block
    }

    /** Queue before activation without touching the source or creating a decoder. */
    @Synchronized fun seek(bit: Long, nextGeneration: Long) {
        check(!closed)
        if (bit !in 0..descriptor.validBitsPerLane || nextGeneration <= generation) throw DsfException("invalid_seek")
        if (activated) input.seek(bit, nextGeneration)
        generation = nextGeneration
        nextBit = bit
    }
    /** Caller supplies the exact epoch only after predecessor retirement. */
    @Synchronized fun activate(admittedGeneration: Long) {
        check(!closed)
        if (activated || admittedGeneration != generation) throw DsfException("invalid_activation_epoch")
        input.activate(nextBit, generation)
        activated = true
    }
    fun cancel() = input.cancel()
    @Synchronized override fun close() { if (!closed) { closed = true; input.close() } }

    companion object {
        fun prepare(owner: OwnedLocalInputLease, cancelled: () -> Boolean): DsfBackend {
            val input = DsfNativeInput.open(DsfNativeIo(owner, cancelled))
            return try { DsfBackend(input) } catch (failure: Throwable) { input.close(); throw failure }
        }
    }
}
