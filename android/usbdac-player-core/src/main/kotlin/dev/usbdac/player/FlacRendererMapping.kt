package dev.usbdac.player

import androidx.media3.exoplayer.source.MediaSource
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi

@OptIn(UnstableApi::class)
internal data class FrozenFlacFrontier(val frontier: FlacAcceptedPcmLedger.Frontier, val codecGeneration: Long,
    val outputIdentity: Any, val period: MediaSource.MediaPeriodId, val source: AdmittedSampleStream,
    val sourceEvidence: ProtectedFlacIsoObserver.Evidence, val presentationTime: FlacSourceFrameLedger.ExactPresentationTime,
    val streamOffsetUs: Long)

/** A source-owned exact timing index paired with the actual decoder-output geometry. */
internal class FlacRendererMapping(
    val source: AdmittedSampleStream,
    val sourceFrames: FlacSourceFrameLedger,
    val acceptedPcm: FlacAcceptedPcmLedger,
    val sampleRate: Int,
    val channels: Int,
    val configurationIdentity: Any,
    val trimIdentity: Any,
    val sourceEvidence: ProtectedFlacIsoObserver.Evidence,
    val discardGate: RestartPcmDiscardGate? = null,
    val firstUnacceptedFrame: Long? = null,
) {
    private var invalid = false
    private var frozen = false
    init { require((discardGate == null) == (firstUnacceptedFrame == null)) }
    var bytesPerSample: Int? = null
        private set
    fun isValid(): Boolean = !invalid && sourceFrames.isCurrent()
    fun invalidate() { invalid = true }
    fun bindOutput(rate: Int, channelCount: Int, sampleBytes: Int): Boolean {
        if (invalid || frozen || rate != sampleRate || channelCount != channels ||
            (bytesPerSample != null && bytesPerSample != sampleBytes) ||
            !sourceFrames.bindOutputGeometry(rate, channelCount, sampleBytes)) { invalid = true; return false }
        bytesPerSample = sampleBytes
        return true
    }
    fun isFrozen(): Boolean = frozen
    fun freeze(): FlacAcceptedPcmLedger.Frontier? {
        if (!isValid() || frozen) return null
        val frontier = acceptedPcm.freezeFrontier() ?: return null
        frozen = true
        return frontier
    }
}
