package dev.usbdac.formats.archive.dsd

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import dev.usbdac.CaptureChannelPosition as P
import dev.usbdac.formats.archive.dsf.DsfBackend
import dev.usbdac.formats.archive.dsf.DsfSpeaker
import dev.usbdac.sourceio.OwnedLocalInputLease

/** DSF's FFmpeg-backed adapter retains its original source owner and typed bit ledger. */
@OptIn(UnstableApi::class)
internal class DsfSource private constructor(private val backend: DsfBackend, owner: OwnedLocalInputLease) : DsdSource {
    private val info = backend.descriptor
    override val descriptor = DsdSourceDescriptor(info.bitRate, info.speakers.map {
        when (it) {
            DsfSpeaker.MONO, DsfSpeaker.FRONT_CENTER -> P.FRONT_CENTER
            DsfSpeaker.FRONT_LEFT -> P.FRONT_LEFT; DsfSpeaker.FRONT_RIGHT -> P.FRONT_RIGHT
            DsfSpeaker.BACK_LEFT -> P.BACK_LEFT; DsfSpeaker.BACK_RIGHT -> P.BACK_RIGHT
            DsfSpeaker.LFE -> P.LOW_FREQUENCY
        }
    }, info.validBitsPerLane, "DSF", owner.resourceReceipt().token)
    override val supportsByteAlignedSeek: Boolean get() = true
    override fun activate(epoch: Long, firstBit: Long) {
        if (firstBit != 0L || epoch != 1L) backend.seek(firstBit, epoch)
        backend.activate(epoch)
    }
    override fun next(): DsdSourceBlock? = backend.next()?.let {
        DsdSourceBlock(it.generation, it.firstSourceBit, it.validBitsPerLane, it.firstBitInByte,
            ByteArray(it.msbInterleaved.remaining()).also { bytes -> it.msbInterleaved.get(bytes) })
    }
    override fun seek(epoch: Long, firstBit: Long) = backend.seek(firstBit, epoch)
    override fun cancel() = backend.cancel()
    override fun close() = backend.close()
    companion object {
        fun prepare(owner: OwnedLocalInputLease, cancelled: () -> Boolean): DsfSource {
            val backend = DsfBackend.prepare(owner, cancelled)
            return try { DsfSource(backend, owner) } catch (failure: Throwable) {
                try { backend.close() } catch (close: Throwable) { if (close !== failure) failure.addSuppressed(close) }
                throw failure
            }
        }
    }
}
