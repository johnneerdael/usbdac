package dev.usbdac.formats.archive.dsd

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import dev.usbdac.CaptureChannelPosition
import dev.usbdac.formats.archive.WavPackNativeInput
import dev.usbdac.formats.archive.WavPackNativeIo
import dev.usbdac.formats.essential.*
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Dedicated lossless native DSD profile; libwavpack's int32 slots hold chronological bytes. */
@OptIn(UnstableApi::class)
internal class WavPackDsdSource private constructor(private val native: WavPackNativeInput,
    override val descriptor: DsdSourceDescriptor) : DsdSource {
    private var epoch = 0L
    private var nextBit = 0L
    override fun activate(epoch: Long, firstBit: Long) {
        if (this.epoch != 0L || epoch <= 0 || firstBit != 0L) throw DsdSourceFailure("wavpack_activation")
        if (epoch > 1) native.seek(0, epoch)
        this.epoch = epoch
    }
    override fun seek(epoch: Long, firstBit: Long) {
        if (epoch <= this.epoch || firstBit != 0L) throw DsdSourceFailure("wavpack_seek")
        native.seek(0, epoch); this.epoch = epoch; nextBit = 0
    }
    override fun next(): DsdSourceBlock? {
        if (epoch == 0L) throw DsdSourceFailure("wavpack_not_active")
        val raw = native.next() ?: run {
            if (nextBit != descriptor.validBitsPerChannel) throw DsdSourceFailure("wavpack_short_source")
            return null
        }
        val b = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        if (b.remaining() < 40 || b.int != 0x32425657) throw DsdSourceFailure("wavpack_block")
        val start = b.long; val frames = b.int; val numeric = b.int; val bytes = b.int
        val group = b.long; val groupFrames = b.int; val verified = b.int
        if (start < 0 || start > Long.MAX_VALUE / 8 || start * 8 != nextBit || frames <= 0 || numeric != 0 || verified != 1 ||
            group < 0 || groupFrames <= 0 || start < group || start - group > groupFrames.toLong() - frames ||
            bytes != b.remaining() || bytes.toLong() != frames.toLong() * descriptor.channels * 4 ||
            frames.toLong() > (descriptor.validBitsPerChannel - nextBit + 7) / 8) throw DsdSourceFailure("wavpack_block")
        val data = ByteArray(frames * descriptor.channels)
        for (i in data.indices) {
            val sample = b.int
            if (sample !in 0..255) throw DsdSourceFailure("wavpack_dsd_sample")
            data[i] = sample.toByte()
        }
        val first = nextBit; val valid = minOf(frames.toLong() * 8, descriptor.validBitsPerChannel - nextBit)
        if (valid % 8 != 0L) {
            val mask = (0xff shl (8 - (valid % 8).toInt())) and 0xff
            for (lane in 0 until descriptor.channels) {
                val index = data.size - descriptor.channels + lane
                data[index] = (data[index].toInt() and mask).toByte()
            }
        }
        nextBit = Math.addExact(nextBit, valid)
        return DsdSourceBlock(epoch, first, valid, 0, data)
    }
    override fun cancel() = native.cancel()
    override fun close() = native.close()
    companion object {
        fun prepare(request: NativeBackendRequest): WavPackDsdSource {
            val input = WavPackNativeInput.prepareDsd(WavPackNativeIo(request.input, request.attemptToken, request.cancelled, false), request.retirementRegistry)
            return try {
                if (input.hybrid()) throw DsdSourceFailure("wavpack_dsd_hybrid_unqualified")
                input.finish(null, null, null, false)
                val info = input.dsdDescriptor()
                val positions = info.channelIdentities.map {
                    when (it) {
                        1 -> CaptureChannelPosition.FRONT_LEFT
                        2 -> CaptureChannelPosition.FRONT_RIGHT
                        3 -> CaptureChannelPosition.FRONT_CENTER
                        else -> throw DsdSourceFailure("wavpack_dsd_channel_identity")
                    }
                }
                WavPackDsdSource(input, DsdSourceDescriptor(info.bitRate, positions,
                    info.validBits, "WavPack DSD", request.input.resourceReceipt().token))
            } catch (failure: Throwable) {
                try { input.close() } catch (close: Throwable) { failure.addSuppressed(close) }
                throw failure
            }
        }
    }
}

/** Distinguish the DSD flag before either WavPack backend owns a candidate. */
@OptIn(UnstableApi::class)
internal class WavPackDsdBackend(private val conversion: DsdPcmConversionPolicy) : NativeAudioBackendRegistration {
    override val id = "archive-wavpack-dsd-to-pcm"
    override fun recognizes(prefix: ByteArray) = prefix.size >= 4 && prefix.copyOfRange(0, 4).contentEquals("wvpk".toByteArray())
    override fun probe(prefix: ByteArray): NativeBackendProbe = when {
        !recognizes(prefix) -> NativeBackendProbe.NOT_CANDIDATE
        prefix.size < 32 -> NativeBackendProbe.NEED_UP_TO_1084
        prefix[27].toInt() and 0x80 != 0 -> NativeBackendProbe.CANDIDATE
        else -> NativeBackendProbe.NOT_CANDIDATE
    }
    override fun prepare(request: NativeBackendRequest): PreparedNativeAudioInput =
        DsdPcmBackend(conversion, id).prepareSource(request) { WavPackDsdSource.prepare(request) }
}
