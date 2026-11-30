package dev.usbdac.player

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import java.nio.ByteBuffer

/** Android remains the PCM output; logical DAC intent supplies only bounded per-player gain. */
@OptIn(UnstableApi::class)
internal class AndroidContinuityAudioSink(private val target: AudioSink,
    private val observer: ObservedAndroidAudioOutputProvider,
    private val controller: PlayerOutputController) : ForwardingAudioSink(target) {
    private var media3Gain = 1f
    private var appliedGain: Float? = null
    private var notedActive = false
    private fun noteActive() { if (!notedActive) { notedActive = true; controller.noteAndroidActive() } }

    override fun setVolume(volume: Float) {
        media3Gain = volume.coerceIn(0f, 1f)
        controller.setProtectedVolumeMultiplier(media3Gain, notify = false)
        appliedGain = null
    }

    private fun applyGain() {
        // No exact USB-to-AudioDeviceInfo association is available here: report/use best effort.
        val gain = (controller.fallbackGain(false, null)?.gain ?: media3Gain).coerceIn(0f, 1f)
        if (appliedGain != gain) { target.setVolume(gain); appliedGain = gain }
    }

    override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
        noteActive()
        applyGain()
        return target.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
    }
    override fun play() { noteActive(); applyGain(); target.play() }
    override fun reset() { target.reset(); appliedGain = null; notedActive = false; controller.noteAndroidRetirement(observer.capturePlayerRetirementFence()) }
    override fun release() { target.release(); appliedGain = null; notedActive = false; controller.noteAndroidRetirement(observer.capturePlayerRetirementFence()) }
}
