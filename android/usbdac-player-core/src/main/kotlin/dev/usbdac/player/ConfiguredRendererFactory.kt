package dev.usbdac.player

import androidx.media3.exoplayer.Renderer

/** Playback-thread-owned construction of the exact configured sink and its renderer. */
internal interface ConfiguredRendererFactory {
    fun prepareSink(leg: ConfiguredOutputLeg, lease: SinkLease, binding: PcmEndpointBinding?): PreparedConfiguredSink
    fun createStockRenderer(prepared: PreparedConfiguredSink): Renderer
    fun createNativeRenderer(prepared: PreparedConfiguredSink): Renderer
}

internal interface PreparedConfiguredSink : AutoCloseable {
    val sink: LeaseAudioSink
    val leg: ConfiguredOutputLeg
    fun preparationCurrent(): Boolean
    fun commitActivation(binding: PcmPlaybackBinding)
    fun retirementProved(): Boolean
}
