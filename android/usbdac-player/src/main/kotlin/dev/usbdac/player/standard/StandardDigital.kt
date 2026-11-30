package dev.usbdac.player.standard

import android.media.AudioDeviceInfo
import android.os.Handler
import androidx.media3.common.util.UnstableApi
import dev.usbdac.player.digital.DigitalFailure
import dev.usbdac.player.digital.DigitalPlaybackPlan
import dev.usbdac.player.digital.DigitalPlaybackSession
import dev.usbdac.player.digital.DigitalRouteEvidence
import dev.usbdac.player.digital.RendererClockObserver

/** Explicit stock Android digital route; custom IEC remains a separate opt-in component. */
@UnstableApi
object StandardDigital {
    fun session(device: AudioDeviceInfo, plan: DigitalPlaybackPlan, generation: () -> Long,
        handler: Handler, onOutputChanged: () -> Unit, onFailure: (DigitalFailure) -> Unit,
        clock: RendererClockObserver, onEvidence: (DigitalRouteEvidence) -> Unit = {}): DigitalPlaybackSession =
        DigitalPlaybackSession(device, plan, generation, handler, onOutputChanged, onFailure, clock, onEvidence)
}
