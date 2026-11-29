package dev.usbdac.player.runtime

/** A prepared offered-audio outcome, not a claim that any decoded PCM tuple was evaluated. */
internal object SelectedAudioVerdict {
    fun noCompatibleTrack(selectedMode: Boolean, settled: Boolean, hasCurrentItem: Boolean, hasError: Boolean,
        offeredAudio: Boolean, selectedAudio: Boolean, outputCommitted: Boolean): Boolean =
        selectedMode && settled && hasCurrentItem && !hasError && offeredAudio && !selectedAudio && !outputCommitted
}
