package dev.usbdac.player

import androidx.media3.common.util.UnstableApi
import dev.usbdac.CaptureChannelPosition
import dev.usbdac.media3.DsdOccurrenceKey
import dev.usbdac.media3.OriginalDsdReport

/** Counter units are source byte-frames, not native wire words or PCM samples. */
@UnstableApi
data class DsdOutputCounterEvidence(val acceptedProducerByteFrames: Long, val playedByteFrames: Long,
    val counterRateHz: Int, val exactness: String = "OUTPUT_COUNTER_ESTIMATE")

@UnstableApi
class DsdTransportEvidence(val target: String, val bitRateHz: Int, val wireRateHz: Int,
    val wireSubslotBytes: Int, wireOrder: List<CaptureChannelPosition>, wireToSource: List<Int>) {
    val wireOrder = java.util.Collections.unmodifiableList(wireOrder.toList())
    val wireToSource = java.util.Collections.unmodifiableList(wireToSource.toList())
}

@UnstableApi
class DsdPlaybackEvidence(val key: DsdOccurrenceKey, val original: OriginalDsdReport,
    val transport: DsdTransportEvidence?, val outputCounter: DsdOutputCounterEvidence?, val presentationEnded: Boolean) {
    init { require(original.key == key) }
}

@UnstableApi
interface DsdEvidenceRenderer { fun dsdEvidence(): DsdPlaybackEvidence? }
