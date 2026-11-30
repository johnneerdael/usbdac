package dev.usbdac.player.digital

import android.media.AudioRouting
import android.media.AudioTrack
import android.os.Handler
import android.os.Build

/** Read-only actual routing and retirement evidence; virtual implementations cannot prove physical output. */
interface DigitalRouteSurface {
    fun observed(): DigitalDeviceIdentity?
    fun observedDevices(): List<DigitalDeviceIdentity> = listOfNotNull(observed())
    fun observationCoverage(): String = "singular_mirroring_unknown"
    fun attach(handler: Handler, onChanged: () -> Unit)
    fun detach()
    fun retirementVerified(): Boolean
}
class AndroidTrackRouteSurface(private val track: AudioTrack) : DigitalRouteSurface {
    private var listener: AudioRouting.OnRoutingChangedListener? = null
    override fun observed() = track.routedDevice?.let(DigitalDeviceIdentity::from)
    override fun observedDevices(): List<DigitalDeviceIdentity> = if (Build.VERSION.SDK_INT>=36)
        track.routedDevices.map(DigitalDeviceIdentity::from) else listOfNotNull(observed())
    override fun observationCoverage() = if (Build.VERSION.SDK_INT>=36) "all_reported_endpoints" else "singular_mirroring_unknown"
    override fun attach(handler: Handler, onChanged: () -> Unit) {
        check(listener==null)
        listener=AudioRouting.OnRoutingChangedListener { onChanged() }.also { track.addOnRoutingChangedListener(it,handler) }
    }
    override fun detach() { listener?.let(track::removeOnRoutingChangedListener); listener=null }
    override fun retirementVerified() = RetirementProof.provesReleased(runCatching { track.state }.getOrNull())
}

/** Carrier-clock evidence is separate from route confirmation and never implies analog playback. */
interface DigitalCarrierClockEvidence { fun carrierClockReliable(): Boolean }
