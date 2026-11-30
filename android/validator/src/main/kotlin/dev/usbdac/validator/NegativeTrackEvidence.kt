package dev.usbdac.validator

import androidx.media3.common.C

/** Latest track selection evidence from the real player, never inferred from an empty output. */
internal data class NegativeTrack(val channels: Int, val support: Int, val selected: Boolean, val mime: String?)
internal object NegativeTrackEvidence {
    fun unsupportedAndUnselected(tracks: List<NegativeTrack>): Boolean = tracks.any {
        it.channels == 3 && !it.selected && it.support in setOf(C.FORMAT_UNSUPPORTED_TYPE, C.FORMAT_UNSUPPORTED_SUBTYPE)
    } && tracks.none { it.selected }
}
