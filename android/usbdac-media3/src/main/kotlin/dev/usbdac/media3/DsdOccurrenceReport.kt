package dev.usbdac.media3

import androidx.media3.common.util.UnstableApi
import dev.usbdac.CaptureChannelPosition

/** Identity is supplied by the period owner, never synthesized from a URI or UI index. */
@UnstableApi
data class DsdOccurrenceKey(val occurrence: NativePcmOccurrence, val sourceIdentity: String,
    val sourceEpoch: Long, val planRevision: Long) {
    init { require(sourceIdentity.isNotBlank() && sourceIdentity.length <= 1024 && sourceEpoch > 0 && planRevision >= 0 && !occurrence.trackId.isNullOrBlank()) }
}

@UnstableApi
class OriginalDsdReport(val key: DsdOccurrenceKey, val bitRateHz: Int,
    orderedChannels: List<CaptureChannelPosition>, val validBitsPerChannel: Long,
    val firstSourceBit: Long, val consumedValidBitsPerChannel: Long,
    val nonSourceTailBitsPerChannel: Int, val sourceEnded: Boolean) {
    val orderedChannels: List<CaptureChannelPosition> = java.util.Collections.unmodifiableList(orderedChannels.toList())
    init {
        require(bitRateHz > 0 && orderedChannels.size in 1..8 && orderedChannels.distinct().size == orderedChannels.size)
        require(validBitsPerChannel > 0 && firstSourceBit >= 0 && firstSourceBit <= validBitsPerChannel)
        require(consumedValidBitsPerChannel in 0..(validBitsPerChannel - firstSourceBit) && nonSourceTailBitsPerChannel in 0..7)
        require(!sourceEnded || consumedValidBitsPerChannel == validBitsPerChannel - firstSourceBit)
        require(sourceEnded || nonSourceTailBitsPerChannel == 0)
    }
}

/** Source identity and epoch supplied by the prepared decoder for occurrence binding. */
@UnstableApi
data class DsdSourceBinding(val sourceIdentity: String, val sourceEpoch: Long, val planRevision: Long = 0) {
    init { require(sourceIdentity.isNotBlank() && sourceIdentity.length <= 1024 && sourceEpoch > 0 && planRevision >= 0) }
}

@UnstableApi
interface DsdReportSource {
    fun dsdSourceBinding(): DsdSourceBinding?

    /** Bind only after the actual period and selected track have been admitted. */
    fun bindDsdOccurrence(key: DsdOccurrenceKey): Boolean
    fun originalDsd(expected: DsdOccurrenceKey): OriginalDsdReport?
}
