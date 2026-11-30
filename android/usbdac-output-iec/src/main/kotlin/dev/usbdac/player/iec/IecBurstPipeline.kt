package dev.usbdac.player.iec

import androidx.media3.exoplayer.audio.AudioOutput
import dev.usbdac.player.IecCodec
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Packer-to-guard handoff. One immutable burst copy is retained through all WAIT/partial retries. */
internal class IecBurstPipeline(private val session: IecPackerBackend, private val expectedCodec: IecCodec,
    private val output: AudioOutput, private val generation: Long, first: QualifiedAu) : AutoCloseable {
    private val occurrence=first.occurrence
    private val anchorPtsUs=first.sourcePtsUs
    private val firstSampleIndex=first.sampleIndex
    private var nextIndex=firstSampleIndex
    private var pending: PackedBurst?=null
    private var buffer: ByteBuffer?=null
    private var inputEnded=false
    private var failed=false
    private var discardRecorded=false
    var sourceAcceptedBytes=0L; private set
    var carrierAcceptedBytes=0L; private set
    var discardedCarrierBytes=0L; private set
    var unacknowledgedSourceBytes=0L; private set
    var unacknowledgedBursts=0; private set
    fun offer(au: QualifiedAu): Boolean {
        check(!failed && !inputEnded && au.generation==generation && au.codec==expectedCodec && au.occurrence===occurrence)
        check(au.sampleIndex==nextIndex && nextIndex>=firstSampleIndex && nextIndex<=Long.MAX_VALUE-1536)
        val steps=(nextIndex-firstSampleIndex)/1536
        check((nextIndex-firstSampleIndex)%1536==0L && steps <= (Long.MAX_VALUE-anchorPtsUs)/32000)
        val expected=anchorPtsUs+steps*32000
        // This source contract declares exact microsecond timestamps: 1536/48000 is exactly 32,000 us.
        check(au.sourcePtsUs==expected) { "IEC source discontinuity" }
        val result=session.offer(au,expected)
        if(result==NativePackerStatus.BACKPRESSURE) return false // input is not consumed
        check(result==NativePackerStatus.ACCEPTED) { "IEC packer refused AU: $result" }
        sourceAcceptedBytes+=au.byteCount; nextIndex+=1536; return true
    }
    /** Returns false on unchanged WAIT or a partial write; never recopies the pending burst. */
    fun pump(): Boolean {
        check(!failed)
        if(pending==null) {
            pending=session.poll() ?: return true
            val bytes=requireNotNull(pending).bytes
            buffer=ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.LITTLE_ENDIAN).apply { put(bytes); flip() }
        }
        val burst=requireNotNull(pending); val data=requireNotNull(buffer); val before=data.position()
        try {
            val completed=output.write(data,1,burst.ptsUs)
            check(data.position()>=before && data.position()<=data.limit())
            if(completed) { check(!data.hasRemaining() && session.ack(burst)); pending=null; buffer=null }
            return completed
        } catch (error: Throwable) {
            failed=true
            settleDiscard()
            throw error
        } finally {
            carrierAcceptedBytes+=(data.position()-before).coerceAtLeast(0)
        }
    }
    enum class PackerEos { DRAINED, PENDING }
    fun finishInput(): PackerEos {
        check(!failed)
        inputEnded=true
        return when(val status=session.finish()) {
            NativePackerStatus.DRAINED -> PackerEos.DRAINED
            NativePackerStatus.PENDING -> PackerEos.PENDING
            else -> error("IEC packer EOS refused: $status")
        }
    }
    fun pendingCarrierBytes(): Int = buffer?.remaining() ?: 0
    fun hasNativeBacklog(): Boolean = session.outstanding().bursts>0
    private fun settleDiscard() {
        if(discardRecorded) return
        val owned=session.outstanding()
        val acceptedPrefix=buffer?.position()?.toLong() ?: 0L
        check(acceptedPrefix<=owned.carrierBytes)
        discardedCarrierBytes+=owned.carrierBytes-acceptedPrefix
        unacknowledgedSourceBytes+=owned.sourceBytes
        unacknowledgedBursts+=owned.bursts
        discardRecorded=true
    }
    override fun close() { settleDiscard(); pending=null; buffer=null; session.close() }
}
