package dev.usbdac.media3

import android.media.AudioDeviceInfo
import androidx.annotation.RestrictTo
import androidx.media3.common.AudioAttributes
import androidx.media3.common.AuxEffectInfo
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.audio.AudioSink

/** Restricted stage and intent bridge for a Player-owned physical PCM endpoint. */
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
interface PlayerPcmOutputConfiguration {
    fun stage(config: AudioSink.AudioSinkConfig, producer: PcmLayoutDescriptor?, numeric: PcmNumericDescriptor?)
    fun setAudioAttributes(attributes: AudioAttributes) {}
    fun setAudioSessionId(id: Int) {}
    fun setPreferredDevice(device: AudioDeviceInfo?) {}
    fun setAuxEffectInfo(effect: AuxEffectInfo) {}
    fun setPlayerId(id: PlayerId) {}
    fun setListener(listener: AudioSink.Listener) {}
}
