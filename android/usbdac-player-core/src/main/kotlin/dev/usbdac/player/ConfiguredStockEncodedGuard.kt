package dev.usbdac.player

import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.audio.AudioOutput
import androidx.media3.exoplayer.audio.AudioOutputProvider
import androidx.media3.exoplayer.audio.AudioTrackAudioOutput
import android.media.AudioTrack
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal interface ConfiguredStockGuardBinding {
    fun bindStockGuard(identity: Any, current: () -> Boolean)
    fun unbindStockGuard(identity: Any)
    fun confirmedStockEncoding(identity: Any): Int?
    fun stockGuardInstalled(): Boolean = false
}

/** Gates stock encoded payload against the exact selected lease and gain intent. */
@UnstableApi
internal class ConfiguredStockEncodedGuard(private val onBlocked: ((() -> Boolean) -> Unit)) {
    private class Binding(val identity: Any, val current: () -> Boolean)
    private class TrackReceipt(val binding: Binding, val observer: ObservedAndroidAudioOutputProvider,
        val generation: AtomicReference<Long?>, val audioTrack: AudioTrack, val encoding: Int,
        val retired: AtomicBoolean, val createdNs: Long)
    private val selected = AtomicReference<Binding?>()
    private val track = AtomicReference<TrackReceipt?>()
    private val gainBits = AtomicInteger(java.lang.Float.floatToRawIntBits(1f))
    fun bind(identity: Any, current: () -> Boolean) {
        val replacement = Binding(identity, current)
        val previous = selected.getAndSet(replacement)
        // A seek may rebind the same slot after its source receipt is renewed. Transfer
        // only that slot's still-live physical output, never an output from another slot.
        if (previous?.identity === identity) {
            val receipt = track.get()
            if (receipt != null && receipt.binding === previous && !receipt.retired.get() &&
                resolved(receipt)) {
                track.compareAndSet(receipt, TrackReceipt(replacement, receipt.observer, receipt.generation,
                    receipt.audioTrack, receipt.encoding, receipt.retired, receipt.createdNs))
            }
        }
    }
    fun unbind(identity: Any) { selected.updateAndGet { if (it?.identity === identity) null else it } }
    private fun valid(binding: Binding?): Boolean = binding != null && selected.get() === binding && runCatching(binding.current).getOrDefault(false)
    fun setGain(value: Float) { require(value.isFinite() && value in 0f..1f); gainBits.set(java.lang.Float.floatToRawIntBits(value)) }
    fun gainBitsForReplay(): Int = gainBits.get()
    fun permitsEncoded() = java.lang.Float.intBitsToFloat(gainBits.get()) == 1f
    private fun resolved(receipt: TrackReceipt): Boolean {
        if (receipt.retired.get() || !runCatching {
            receipt.audioTrack.state == AudioTrack.STATE_INITIALIZED && receipt.audioTrack.format.encoding == receipt.encoding
        }.getOrDefault(false)) return false
        // This track was returned by this observer. A sole live generation can only
        // be its own while the captured track remains initialized and unretired.
        val current = receipt.observer.currentGeneration() ?: return false
        val previous = receipt.generation.get()
        if (previous == null) receipt.generation.compareAndSet(null, current)
        return receipt.generation.get() == current
    }
    fun confirmedEncoding(identity: Any): Int? {
        val receipt = track.get() ?: return null
        return receipt.encoding.takeIf {
            receipt.binding.identity === identity && valid(receipt.binding) && resolved(receipt)
        }
    }
    fun blocked() { val binding = selected.get() ?: return; onBlocked { valid(binding) } }
    fun wrap(provider: AudioOutputProvider, observer: ObservedAndroidAudioOutputProvider): AudioOutputProvider = object : AudioOutputProvider by provider {
        override fun getAudioOutput(config: AudioOutputProvider.OutputConfig): AudioOutput {
            val output = provider.getAudioOutput(config)
            val binding = selected.get()
            val audioTrack = runCatching { (output as? AudioTrackAudioOutput)?.audioTrack }.getOrNull()
            val encoding = runCatching { audioTrack?.takeIf { it.state == AudioTrack.STATE_INITIALIZED }?.format?.encoding }.getOrNull()
            val retired = AtomicBoolean(false)
            val receipt = if (binding != null && audioTrack != null && encoding != null && encoding == config.encoding)
                TrackReceipt(binding, observer, AtomicReference(null), audioTrack, encoding, retired, System.nanoTime()) else null
            track.set(receipt)
            val pcm = encoding != null && Util.isEncodingLinearPcm(encoding)
            return object : AudioOutput by output {
                private var appliedGain: Int? = null
                private fun allowed(): Boolean {
                    val current = track.get() ?: return false
                    return receipt != null && !retired.get() && current.audioTrack === audioTrack &&
                        current.generation === receipt.generation && confirmedEncoding(current.binding.identity) == encoding
                }
                override fun setVolume(volume: Float) {
                    if (!allowed()) return
                    if (pcm) { val bits = gainBits.get(); output.setVolume(java.lang.Float.intBitsToFloat(bits)); appliedGain = bits }
                    else if (volume == 1f && permitsEncoded()) output.setVolume(1f)
                }
                override fun write(buffer: ByteBuffer, encodedAccessUnitCount: Int, presentationTimeUs: Long): Boolean {
                    if (!allowed()) {
                        if (receipt == null || !retired.get() && valid(track.get()?.binding) &&
                            System.nanoTime() - receipt.createdNs >= 5_000_000_000L)
                            throw IllegalStateException("Stock AudioTrack ownership could not be established")
                        return false
                    }
                    if (pcm) {
                        val bits = gainBits.get()
                        if (appliedGain != bits) { output.setVolume(java.lang.Float.intBitsToFloat(bits)); appliedGain = bits }
                    } else if (!permitsEncoded()) {
                        val blockedBinding = track.get()?.binding
                        onBlocked { blockedBinding != null && track.get()?.binding === blockedBinding && allowed() }
                        return false
                    }
                    return output.write(buffer, encodedAccessUnitCount, presentationTimeUs)
                }
                override fun release() {
                    retired.set(true)
                    track.updateAndGet { if (it?.retired === retired) null else it }
                    output.release()
                }
            }
        }
    }
}
