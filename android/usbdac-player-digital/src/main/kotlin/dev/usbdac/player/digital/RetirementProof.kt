package dev.usbdac.player.digital

import android.media.AudioTrack

/** onReleased alone is insufficient: stock dispatches it from a finally block. */
internal object RetirementProof {
    fun provesReleased(trackState: Int?) = trackState == AudioTrack.STATE_UNINITIALIZED
}
