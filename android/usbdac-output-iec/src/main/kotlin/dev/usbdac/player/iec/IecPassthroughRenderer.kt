package dev.usbdac.player.iec

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.BaseRenderer
import androidx.media3.exoplayer.MediaClock
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.Renderer
import androidx.media3.common.AudioAttributes
import androidx.media3.common.AuxEffectInfo
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import android.os.Handler
import androidx.media3.exoplayer.source.MediaSource
import dev.usbdac.player.IecAdmittedSampleStream
import dev.usbdac.player.ClearLegBoundaryFinalizer
import dev.usbdac.player.ClearLegBoundaryProgress
import dev.usbdac.player.ClearLegBoundaryReceipt
import androidx.media3.exoplayer.source.SampleStream

/** Both arguments remain in Media3 renderer time; normalization happens only afterwards. */
internal fun isIecPreTarget(rendererTimeUs: Long, resetPositionUs: Long) = rendererTimeUs < resetPositionUs

/** Clear coded extractor samples only; no MediaCodec, PCM interpretation or independent wall clock. */
@UnstableApi
internal class IecPassthroughRenderer(private val sink: AudioSink, private val control: IecAudioSink,
    handler: Handler, listener: AudioRendererEventListener) : BaseRenderer(C.TRACK_TYPE_AUDIO), MediaClock, ClearLegBoundaryFinalizer {
    private val events=AudioRendererEventListener.EventDispatcher(handler,listener)
    private val input=DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_DIRECT)
    private var currentFormat: Format?=null
    private var period: MediaSource.MediaPeriodId?=null
    private var occurrence: SourceOccurrence?=null
    private var pending=false
    private var ended=false
    private var clearBoundaryMarker: Any?=null
    private var clearBoundaryStream: SampleStream?=null
    private var clearBoundaryStarted=false
    private var clearBoundaryPlayIntent: Boolean?=null
    private var clearBoundaryReceipt: ClearLegBoundaryReceipt?=null
    private var positionUs=0L
    override fun getName()="usbdac-iec-passthrough"
    override fun getMediaClock(): MediaClock=this
    override fun supportsFormat(format: Format): Int = RendererCapabilities.create(
        if(format.drmInitData==null && format.cryptoType==C.CRYPTO_TYPE_NONE && sink.supportsFormat(format)) C.FORMAT_HANDLED else C.FORMAT_UNSUPPORTED_SUBTYPE)
    override fun onEnabled(joining: Boolean, mayRenderStartOfStream: Boolean) {
        sink.setListener(object : AudioSink.Listener {
            override fun onPositionDiscontinuity()=Unit
            override fun onUnderrun(bufferSize: Int,bufferSizeMs: Long,elapsedSinceLastFeedMs: Long)=Unit
            override fun onSkipSilenceEnabledChanged(skipSilenceEnabled: Boolean)=Unit
            override fun onAudioSessionIdChanged(audioSessionId: Int) { events.audioSessionIdChanged(audioSessionId) }
        })
    }
    override fun onStreamChanged(formats: Array<out Format>,startPositionUs: Long,offsetUs: Long,mediaPeriodId: MediaSource.MediaPeriodId) {
        val old=period
        if(old!=null && (old.periodUid!=mediaPeriodId.periodUid || old.windowSequenceNumber!=mediaPeriodId.windowSequenceNumber))
            throw createRendererException(IllegalStateException("IEC occurrence replacement requires new selection"),currentFormat,PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED)
        period=mediaPeriodId
    }
    override fun onPositionReset(positionUs: Long,joining: Boolean,sampleStreamIsResetToKeyFrame: Boolean) {
        sink.flush(); pending=false; ended=false; occurrence=null; input.clear(); this.positionUs=positionUs
        clearBoundaryMarker=null; clearBoundaryStream=null; clearBoundaryStarted=false; clearBoundaryReceipt=null
        clearBoundaryPlayIntent=null
        // Renderer reset follows source seek; the control also requires the newly admitted AU before ACK.
        val currentPeriod=period
        if(currentPeriod!=null && !timeline.isEmpty) {
            val windowOffset=timeline.getPeriodByUid(currentPeriod.periodUid,androidx.media3.common.Timeline.Period()).positionInWindowUs
            control.onActualSourceReset(Math.subtractExact(positionUs,streamOffsetUs),windowOffset)
        }
    }
    override fun onStarted() { sink.play() }
    override fun onStopped() { sink.pause(); clearBoundaryPlayIntent=null }
    override fun onDisabled() { sink.release(); pending=false; input.clear(); clearBoundaryMarker=null; clearBoundaryStream=null; clearBoundaryReceipt=null; clearBoundaryStarted=false; clearBoundaryPlayIntent=null }
    override fun onReset() { sink.reset() }
    override fun onRelease() { sink.release() }
    override fun render(positionUs: Long,elapsedRealtimeUs: Long) {
        try {
            if(ended || clearBoundaryMarker!=null) return
            if(!pending) {
                input.clear(); val holder=formatHolder
                when(readSource(holder,input,0)) {
                    C.RESULT_NOTHING_READ -> return
                    C.RESULT_FORMAT_READ -> {
                        val next=requireNotNull(holder.format)
                        if(currentFormat!=null && currentFormat!=next) throw IllegalStateException("IEC format change requires new selection")
                        currentFormat=next
                        sink.configure(AudioSink.AudioSinkConfig.Builder(next).setTimeline(timeline).setMediaPeriodId(requireNotNull(period)).build())
                        return
                    }
                    C.RESULT_BUFFER_READ -> {
                        if(input.isEndOfStream) { sink.playToEndOfStream(); ended=true; return }
                        if(input.isEncrypted) throw IllegalStateException("Protected sample")
                        if(isIecPreTarget(input.timeUs,lastResetPositionUs)) return // admitted extractor preroll, never packed or emitted
                        val admittedStream=stream as? IecAdmittedSampleStream ?: throw IllegalStateException("IEC source admission unavailable")
                        val admitted=admittedStream.iecAdmittedSource() ?: throw IllegalStateException("IEC source admission unavailable")
                        val current=requireNotNull(period)
                        if(admitted.windowSequence!=current.windowSequenceNumber) throw IllegalStateException("IEC occurrence changed")
                        if(occurrence==null) {
                            val binding=control.bindOccurrence(admittedStream,current.periodUid,current.windowSequenceNumber)
                            occurrence=SourceOccurrence(binding,currentFormat?.id ?: "audio",0).also(control::setOccurrence)
                        }
                        else if(occurrence?.admission!==admitted) throw IllegalStateException("IEC admitted source identity changed")
                        input.flip(); pending=true
                    }
                }
            }
            val bytes=requireNotNull(input.data)
            if(sink.handleBuffer(bytes,input.timeUs-streamOffsetUs,1)) { pending=false; input.clear() }
        } catch (error: Throwable) {
            throw createRendererException(error,currentFormat,PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED)
        }
    }

    override fun requestClearBoundary(expectedStream: SampleStream, marker: Any): Boolean {
        if (ended || stream !== expectedStream || clearBoundaryMarker != null) return false
        clearBoundaryStream = expectedStream; clearBoundaryMarker = marker
        return true
    }

    override fun setBoundaryPlayIntent(marker: Any, shouldPlay: Boolean) {
        if (marker !== clearBoundaryMarker || stream !== clearBoundaryStream) return
        if (clearBoundaryPlayIntent == shouldPlay) return
        clearBoundaryPlayIntent = shouldPlay
        if (shouldPlay) sink.play() else sink.pause()
    }

    override fun advanceClearBoundary(marker: Any): ClearLegBoundaryProgress {
        val expected = clearBoundaryStream
        if (expected == null || marker !== clearBoundaryMarker || stream !== expected)
            return ClearLegBoundaryProgress.Unavailable("IEC boundary identity changed")
        return try {
            if (pending) {
                val bytes = requireNotNull(input.data)
                if (!sink.handleBuffer(bytes, input.timeUs - streamOffsetUs, 1)) return ClearLegBoundaryProgress.Waiting
                pending = false; input.clear()
            }
            if (!clearBoundaryStarted) {
                if (!control.beginClearBoundary()) return ClearLegBoundaryProgress.Unavailable("IEC clear work cannot be finalized")
                clearBoundaryStarted = true
            }
            val result = control.advanceClearBoundary()
            when (result.state) {
                IecAudioSink.ClearBoundaryState.WAITING -> ClearLegBoundaryProgress.Waiting
                IecAudioSink.ClearBoundaryState.UNAVAILABLE -> ClearLegBoundaryProgress.Unavailable("IEC clear drain unavailable")
                IecAudioSink.ClearBoundaryState.SUBMITTED, IecAudioSink.ClearBoundaryState.DRAINED -> {
                    val receipt = clearBoundaryReceipt ?: ClearLegBoundaryReceipt(expected, marker,
                        result.acceptedAccessUnits, result.acceptedCarrierBytes).also { clearBoundaryReceipt = it }
                    if (receipt.acceptedAccessUnits != result.acceptedAccessUnits || receipt.acceptedCarrierBytes != result.acceptedCarrierBytes)
                        ClearLegBoundaryProgress.Unavailable("IEC clear accounting changed")
                    else if (result.state == IecAudioSink.ClearBoundaryState.DRAINED) ClearLegBoundaryProgress.Drained(receipt)
                    else ClearLegBoundaryProgress.Submitted(receipt)
                }
            }
        } catch (_: Exception) {
            ClearLegBoundaryProgress.Unavailable("IEC clear finalization failed")
        }
    }
    override fun isReady(): Boolean = control.isOutputUsable() && (pending || isSourceReady)
    override fun isEnded(): Boolean = ended && sink.isEnded
    override fun handleMessage(messageType: Int, message: Any?) {
        when(messageType) {
            Renderer.MSG_SET_VOLUME -> sink.setVolume(message as Float)
            Renderer.MSG_SET_AUDIO_ATTRIBUTES -> sink.setAudioAttributes(message as AudioAttributes)
            Renderer.MSG_SET_AUDIO_SESSION_ID -> sink.setAudioSessionId(message as Int)
            Renderer.MSG_SET_AUX_EFFECT_INFO -> sink.setAuxEffectInfo(message as AuxEffectInfo)
            Renderer.MSG_SET_SKIP_SILENCE_ENABLED -> sink.setSkipSilenceEnabled(message as Boolean)
            Renderer.MSG_SET_PREFERRED_AUDIO_DEVICE -> sink.setPreferredDevice(message as? android.media.AudioDeviceInfo)
            Renderer.MSG_SET_VIRTUAL_DEVICE_ID -> sink.setVirtualDeviceId(message as Int)
            Renderer.MSG_SET_AUDIO_OUTPUT_PROVIDER -> throw IllegalStateException("IEC output provider cannot be replaced")
            else -> super.handleMessage(messageType,message)
        }
    }
    override fun getPositionUs(): Long {
        val next=sink.getCurrentPositionUs(ended)
        if(next!=AudioSink.CURRENT_POSITION_NOT_SET) positionUs=next+streamOffsetUs
        return positionUs
    }
    override fun setPlaybackParameters(playbackParameters: PlaybackParameters) { sink.setPlaybackParameters(playbackParameters) }
    override fun getPlaybackParameters(): PlaybackParameters=sink.playbackParameters
    override fun hasSkippedSilenceSinceLastCall()=false
}
