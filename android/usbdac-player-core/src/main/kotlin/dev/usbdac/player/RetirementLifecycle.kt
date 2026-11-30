package dev.usbdac.player

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ForwardingRenderer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import java.nio.ByteBuffer

/** Lifecycle observation only; capabilities, clock, stream and samples are delegated unchanged. */
@OptIn(UnstableApi::class)
internal class RetirementRenderer(renderer: Renderer, private val ticket: PlaybackRetirementTicket) : ForwardingRenderer(renderer) {
    override fun disable() { try { super.disable() } catch (error: Throwable) { ticket.failed("renderer disable failed: ${error.javaClass.simpleName}"); throw error } }
    override fun reset() { try { super.reset() } catch (error: Throwable) { ticket.failed("renderer reset failed: ${error.javaClass.simpleName}"); throw error } }
    override fun release() {
        ticket.releaseRequested()
        try { super.release(); ticket.quiescent() }
        catch (error: Throwable) { ticket.failed("renderer release failed: ${error.javaClass.simpleName}"); throw error }
    }
}

/** Observes ordinary stock sink calls before Media3 can swallow a delegated exception. */
@OptIn(UnstableApi::class)
internal class RetirementAudioSink(sink: AudioSink, private val ticket: PlaybackRetirementTicket) : ForwardingAudioSink(sink) {
    override fun configure(config: AudioSink.AudioSinkConfig) {
        try { super.configure(config) } catch (error: Throwable) { ticket.diagnostic("sink configure failed: ${error.javaClass.simpleName}"); throw error }
    }
    override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean =
        try { super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount) }
        catch (error: Throwable) { ticket.diagnostic("sink write failed: ${error.javaClass.simpleName}"); throw error }
    override fun flush() { try { super.flush() } catch (error: Throwable) { ticket.failed("sink flush failed: ${error.javaClass.simpleName}"); throw error } }
    override fun reset() { try { super.reset() } catch (error: Throwable) { ticket.failed("sink reset failed: ${error.javaClass.simpleName}"); throw error } }
    override fun release() {
        ticket.releaseRequested()
        try { super.release(); ticket.quiescent() }
        catch (error: Throwable) { ticket.failed("sink release failed: ${error.javaClass.simpleName}"); throw error }
    }
}

/** Lifecycle wrapper that preserves PolicyAudioSink's optional typed capabilities. */
@OptIn(UnstableApi::class)
internal class RetirementPolicyAudioSink(delegate: AudioSink, androidOutput: Boolean, unavailable: (() -> Unit)?,
    layouts: PcmSourceLayoutRegistry?, onLayout: ((dev.usbdac.media3.PcmLayoutReport?) -> Unit)?,
    onTrack: ((AudioSink.AudioTrackConfig) -> Unit)?, onConfigure: (androidx.media3.common.Format) -> Unit,
    private val ticket: PlaybackRetirementTicket) : PolicyAudioSink(delegate, androidOutput, unavailable, layouts, onLayout, onTrack, onConfigure) {
    override fun configure(config: AudioSink.AudioSinkConfig) {
        try { super.configure(config) } catch (error: Throwable) { ticket.diagnostic("sink configure failed: ${error.javaClass.simpleName}"); throw error }
    }
    override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean =
        try { super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount) }
        catch (error: Throwable) { ticket.diagnostic("sink write failed: ${error.javaClass.simpleName}"); throw error }
    override fun flush() { try { super.flush() } catch (error: Throwable) { ticket.failed("sink flush failed: ${error.javaClass.simpleName}"); throw error } }
    override fun reset() { try { super.reset() } catch (error: Throwable) { ticket.failed("sink reset failed: ${error.javaClass.simpleName}"); throw error } }
    override fun release() {
        ticket.releaseRequested()
        try { super.release(); ticket.quiescent() }
        catch (error: Throwable) { ticket.failed("sink release failed: ${error.javaClass.simpleName}"); throw error }
    }
}
