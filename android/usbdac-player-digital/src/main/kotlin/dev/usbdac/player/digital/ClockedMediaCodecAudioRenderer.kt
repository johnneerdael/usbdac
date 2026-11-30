package dev.usbdac.player.digital

import android.content.Context
import android.os.Handler
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.MediaCodecAudioRenderer
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.DecoderReuseEvaluation
import java.nio.ByteBuffer

/** Advisory renderer position; this is not evidence that packets were rendered. */
fun interface RendererClockObserver { fun onRendererClockUs(positionUs: Long) }

@UnstableApi
class ClockedMediaCodecAudioRenderer(context: Context, selector: MediaCodecSelector, enableFallback: Boolean,
    handler: Handler, listener: AudioRendererEventListener, private val sink: AudioSink, private val clock: RendererClockObserver,
    private val requireDirectCoded: Boolean = false) :
    MediaCodecAudioRenderer(context, selector, enableFallback, handler, listener, sink), dev.usbdac.player.ClearLegBoundaryFinalizer {
    private var boundaryMarker: Any? = null
    private var boundaryPlayIntent = false
    override fun requestClearBoundary(expectedStream: androidx.media3.exoplayer.source.SampleStream, marker: Any): Boolean {
        if (!requireDirectCoded || stream !== expectedStream || boundaryMarker != null && boundaryMarker !== marker) return false
        val accepted = (sink as? dev.usbdac.player.ConfiguredClearPrefixSink)?.requestConfiguredBoundary(expectedStream, marker) == true
        if (accepted) boundaryMarker = marker
        return accepted
    }
    override fun setBoundaryPlayIntent(marker: Any, shouldPlay: Boolean) { if (boundaryMarker === marker) boundaryPlayIntent = shouldPlay }
    override fun advanceClearBoundary(marker: Any): dev.usbdac.player.ClearLegBoundaryProgress =
        if (boundaryMarker !== marker) dev.usbdac.player.ClearLegBoundaryProgress.Unavailable("clear_prefix_marker_changed")
        else (sink as? dev.usbdac.player.ConfiguredClearPrefixSink)?.configuredBoundaryProgress(marker, boundaryPlayIntent)
            ?: dev.usbdac.player.ClearLegBoundaryProgress.Unavailable("clear_prefix_sink_missing")
    override fun supportsFormat(mediaCodecSelector: MediaCodecSelector, format: Format): Int {
        if (requireDirectCoded && sink.getFormatSupport(format) != AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY)
            return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_SUBTYPE)
        return super.supportsFormat(mediaCodecSelector, format)
    }
    override fun onInputFormatChanged(formatHolder: FormatHolder): DecoderReuseEvaluation? {
        val format = formatHolder.format
        if (requireDirectCoded && (format == null || sink.getFormatSupport(format) != AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY))
            throw createRendererException(IllegalStateException("Adaptive format is not authorized by the digital plan"), format,
                PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED)
        return super.onInputFormatChanged(formatHolder)
    }
    override fun processOutputBuffer(positionUs: Long, elapsedRealtimeUs: Long, codec: MediaCodecAdapter?, buffer: ByteBuffer?,
        bufferIndex: Int, bufferFlags: Int, sampleCount: Int, bufferPresentationTimeUs: Long,
        isDecodeOnlyBuffer: Boolean, isLastBuffer: Boolean, format: Format): Boolean {
        if (isDecodeOnlyBuffer) (sink as? dev.usbdac.player.ConfiguredClearPrefixSink)?.configuredOutputUncertain()
        clock.onRendererClockUs(positionUs)
        return super.processOutputBuffer(positionUs, elapsedRealtimeUs, codec, buffer, bufferIndex, bufferFlags,
            sampleCount, bufferPresentationTimeUs, isDecodeOnlyBuffer, isLastBuffer, format)
    }
}
