package dev.usbdac.formats.essential

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.TrackGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.TransferListener
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.LoadingInfo
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.source.BaseMediaSource
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.exoplayer.source.SinglePeriodTimeline
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.Allocator
import dev.usbdac.sourceio.OwnedLocalInputLease
import java.io.IOException
import java.math.BigInteger
import java.util.ArrayDeque

/** One frame-addressed child over the already-granted local owner; it never opens a path. */
@OptIn(UnstableApi::class)
internal class FrameAddressedWaveSource(private val item: MediaItem, private val owner: OwnedLocalInputLease,
    private val evidence: RiffPcmLayoutEvidence.Clear, private val proof: RiffLayoutLeaseEvidence,
    private val onRetired: (Boolean) -> Unit) : BaseMediaSource() {
    private val geometry = FrameWaveGeometry(evidence.sampleRate, evidence.channels, evidence.bits, evidence.dataOffset, evidence.dataBytes)
    init { require(evidence.dataOffset <= owner.grantedLength() && evidence.dataBytes <= owner.grantedLength() - evidence.dataOffset) }
    private var period: FrameAddressedWavePeriod? = null
    override fun getMediaItem() = item
    override fun prepareSourceInternal(mediaTransferListener: TransferListener?) {
        refreshSourceInfo(SinglePeriodTimeline(geometry.durationUs(), true, false, false, null, item))
    }
    override fun maybeThrowSourceInfoRefreshError() = Unit
    override fun createPeriod(id: MediaSource.MediaPeriodId, allocator: Allocator, startPositionUs: Long): MediaPeriod {
        check(period == null)
        return FrameAddressedWavePeriod(owner, evidence, geometry, proof, onRetired).also { period = it }
    }
    override fun releasePeriod(mediaPeriod: MediaPeriod) { check(period === mediaPeriod); period?.release(); period = null }
    override fun releaseSourceInternal() { check(period == null) }
}

internal data class FrameWaveGeometry(val rate: Int, val channels: Int, val bits: Int, val dataOffset: Long, val dataBytes: Long) {
    val align: Int = Math.multiplyExact(channels, bits / 8)
    val frames: Long = dataBytes / align
    init { require(rate in 1..384000 && channels in setOf(6, 8) && bits in setOf(16, 24, 32) && dataOffset >= 0 && dataBytes >= 0 && dataBytes % align == 0L) }
    fun frameAtOrAfter(positionUs: Long): Long {
        require(positionUs >= 0)
        return try { BigInteger.valueOf(positionUs).multiply(BigInteger.valueOf(rate.toLong())).add(BigInteger.valueOf(999999))
            .divide(BigInteger.valueOf(1_000_000)).min(BigInteger.valueOf(frames)).longValueExact() }
        catch (_: ArithmeticException) { throw NativeFormatException("WAVE frame position overflow") }
    }
    fun timeUs(frame: Long): Long {
        require(frame in 0..frames)
        return try { BigInteger.valueOf(frame).multiply(BigInteger.valueOf(1_000_000)).divide(BigInteger.valueOf(rate.toLong())).longValueExact() }
        catch (_: ArithmeticException) { throw NativeFormatException("WAVE frame time overflow") }
    }
    fun bytePosition(frame: Long): Long {
        require(frame in 0..frames)
        return try { Math.addExact(dataOffset, Math.multiplyExact(frame, align.toLong())) }
        catch (_: ArithmeticException) { throw NativeFormatException("WAVE frame offset overflow") }
    }
    fun durationUs() = timeUs(frames)
}

/** The worker owns positional I/O; the SampleStream never waits for it. */
@OptIn(UnstableApi::class)
internal class FrameAddressedWavePeriod(private val owner: OwnedLocalInputLease, private val evidence: RiffPcmLayoutEvidence.Clear,
    private val geometry: FrameWaveGeometry, private val proof: RiffLayoutLeaseEvidence, private val onRetired: (Boolean) -> Unit,
    post: ((() -> Unit) -> Unit)? = null) : MediaPeriod {
    private data class Packet(val generation: Long, val first: Long, val frames: Int, val bytes: ByteArray)
    private val lock = Object()
    private val dispatch: ((() -> Unit) -> Unit) = post ?: Handler(checkNotNull(Looper.myLooper())).let { handler -> { action: () -> Unit -> handler.post(action); Unit } }
    private val queue = ArrayDeque<Packet>(); private val receipt = owner.resourceReceipt()
    private var generation = 0L; private var requestedFrame = 0L; private var positionPending = true
    private var loadedFrame = 0L; private var eof = false; private var selected = false; private var everSelected = false; private var released = false; private var reading = false
    private var failure: IOException? = null; private var callback: MediaPeriod.Callback? = null
    private val encoding = when (geometry.bits) { 16 -> C.ENCODING_PCM_16BIT; 24 -> C.ENCODING_PCM_24BIT; else -> C.ENCODING_PCM_32BIT }
    private val format = Format.Builder().setSampleMimeType("audio/raw").setSampleRate(geometry.rate).setChannelCount(geometry.channels)
        .setChannelMask(evidence.androidMask).setPcmEncoding(encoding).build()
    private val tracks = TrackGroupArray(TrackGroup(format)); private val stream = WaveStream()
    private val worker = Thread(::load, "usbdac-wave-frame-reader").apply { isDaemon = true; start() }
    override fun prepare(callback: MediaPeriod.Callback, positionUs: Long) {
        this.callback = callback
        if (positionUs > 0) request(positionUs)
        callback.onPrepared(this)
    }
    override fun maybeThrowPrepareError() { synchronized(lock) { failure?.let { throw it } } }
    override fun getTrackGroups() = tracks
    override fun selectTracks(selections: Array<out ExoTrackSelection?>, mayRetainStreamFlags: BooleanArray,
        streams: Array<SampleStream?>, streamResetFlags: BooleanArray, positionUs: Long): Long {
        var chosen = false
        for (i in selections.indices) {
            if (selections[i] == null) streams[i] = null else {
                check(!chosen); chosen = true
                if (streams[i] !== stream || !mayRetainStreamFlags[i]) { streams[i] = stream; streamResetFlags[i] = true }
            }
        }
        synchronized(lock) {
            if (chosen && !selected && (everSelected || geometry.frameAtOrAfter(positionUs) != requestedFrame)) requestLocked(positionUs)
            if (chosen) everSelected = true
            selected = chosen; lock.notifyAll()
        }
        return positionUs
    }
    private fun request(positionUs: Long): Long = synchronized(lock) { requestLocked(positionUs) }
    private fun requestLocked(positionUs: Long): Long {
        check(!released); check(generation < Long.MAX_VALUE)
        val frame = geometry.frameAtOrAfter(positionUs); generation++; requestedFrame = frame; positionPending = true
        loadedFrame = frame; eof = false; failure = null; queue.clear(); stream.resetFormat(); lock.notifyAll()
        return geometry.timeUs(frame)
    }
    override fun seekToUs(positionUs: Long) = request(positionUs)
    override fun getAdjustedSeekPositionUs(positionUs: Long, seekParameters: SeekParameters) = geometry.timeUs(geometry.frameAtOrAfter(positionUs))
    override fun readDiscontinuity() = C.TIME_UNSET
    override fun discardBuffer(positionUs: Long, toKeyframe: Boolean) = Unit
    override fun getBufferedPositionUs(): Long = synchronized(lock) { if (eof) C.TIME_END_OF_SOURCE else geometry.timeUs(loadedFrame) }
    override fun getNextLoadPositionUs(): Long = synchronized(lock) { if (eof) C.TIME_END_OF_SOURCE else geometry.timeUs(loadedFrame) }
    override fun continueLoading(loadingInfo: LoadingInfo) = false
    override fun isLoading() = synchronized(lock) { !released && reading }
    override fun reevaluateBuffer(positionUs: Long) = Unit
    fun release() { synchronized(lock) { if (released) return; released = true; queue.clear(); lock.notifyAll() }; worker.interrupt() }
    private fun load() {
        var clean = true
        var verifiedGeneration = -1L
        try {
            while (true) {
                val claim = synchronized(lock) {
                    while (!released && (!selected || (!positionPending && (failure != null || eof || queue.size >= 8)))) lock.wait()
                    if (released) return
                    if (positionPending) { positionPending = false; generation to requestedFrame } else generation to loadedFrame
                }
                val token = claim.first; val first = claim.second
                try {
                    if (verifiedGeneration != token) {
                        if (!proof.authorize()) throw IOException("WAVE source proof unavailable")
                        proof.beforeReposition()
                        verifiedGeneration = token
                    }
                    if (owner.resourceReceipt() != receipt) throw IOException("WAVE source owner changed")
                    owner.validateIdentity()
                    if (first == geometry.frames) {
                        synchronized(lock) { if (!released && token == generation && !positionPending) { eof = true; loadedFrame = first; lock.notifyAll(); postContinue(token) } }
                        continue
                    }
                    val count = minOf(1024L, geometry.frames - first, 65536L / geometry.align).toInt()
                    val bytes = ByteArray(Math.multiplyExact(count, geometry.align)); var read = 0
                    val deadline = SystemClock.elapsedRealtime() + 2000; var operations = 0
                    val valid = synchronized(lock) { if (released || token != generation || positionPending) false else { reading = true; true } }
                    if (!valid) continue
                    while (read < bytes.size) {
                        if (synchronized(lock) { released || token != generation || positionPending }) break
                        if (owner.isCancelled()) throw IOException("WAVE source cancelled")
                        if (++operations > 128 || SystemClock.elapsedRealtime() > deadline) throw IOException("WAVE source read limit")
                        val n = owner.readAt(Math.addExact(geometry.bytePosition(first), read.toLong()), bytes, read, bytes.size - read)
                        if (n <= 0 || n > bytes.size - read) throw IOException("WAVE PCM read failed")
                        read += n
                    }
                    if (owner.isCancelled() && synchronized(lock) { !released && token == generation && !positionPending })
                        throw IOException("WAVE source cancelled")
                    owner.validateIdentity()
                    if (owner.resourceReceipt() != receipt) throw IOException("WAVE source owner changed")
                    synchronized(lock) {
                        reading = false
                        if (!released && token == generation && !positionPending && read == bytes.size) {
                            queue.addLast(Packet(token, first, count, bytes)); loadedFrame = first + count; lock.notifyAll(); postContinue(token)
                        }
                    }
                } catch (error: Exception) {
                    synchronized(lock) {
                        reading = false
                        if (!released && token == generation && !positionPending) { failure = error as? IOException ?: IOException("WAVE read failed", error); lock.notifyAll(); postContinue(token) }
                    }
                }
            }
        } catch (_: InterruptedException) { synchronized(lock) { if (!released) clean = false } }
        catch (_: Throwable) { clean = false }
        finally { onRetired(clean) }
    }
    private fun postContinue(token: Long) { dispatch { if (synchronized(lock) { !released && token == generation }) callback?.onContinueLoadingRequested(this) } }
    private inner class WaveStream : SampleStream {
        private var formatSent = false
        fun resetFormat() { formatSent = false }
        override fun isReady(): Boolean = synchronized(lock) { !released && failure == null && (!formatSent || queue.isNotEmpty() || eof) }
        override fun maybeThrowError() { synchronized(lock) { failure?.let { throw it } } }
        override fun skipData(positionUs: Long): Int = synchronized(lock) {
            var skipped = 0
            while (queue.isNotEmpty()) { val packet = queue.first(); if (geometry.timeUs(packet.first + packet.frames) > positionUs) break; queue.removeFirst(); skipped++ }
            lock.notifyAll(); skipped
        }
        override fun readData(holder: FormatHolder, buffer: DecoderInputBuffer, readFlags: Int): Int = synchronized(lock) {
            if (released || failure != null) return C.RESULT_NOTHING_READ
            if (!formatSent || readFlags and SampleStream.FLAG_REQUIRE_FORMAT != 0) {
                holder.clear(); holder.format = format
                if (readFlags and SampleStream.FLAG_PEEK == 0) formatSent = true
                return C.RESULT_FORMAT_READ
            }
            val packet = queue.peekFirst()
            if (packet == null) {
                if (!eof) return C.RESULT_NOTHING_READ
                buffer.clear(); buffer.addFlag(C.BUFFER_FLAG_END_OF_STREAM); return C.RESULT_BUFFER_READ
            }
            buffer.clear(); buffer.timeUs = geometry.timeUs(packet.first); buffer.addFlag(C.BUFFER_FLAG_KEY_FRAME)
            if (readFlags and SampleStream.FLAG_OMIT_SAMPLE_DATA == 0) { buffer.ensureSpaceForWrite(packet.bytes.size); checkNotNull(buffer.data).put(packet.bytes) }
            if (readFlags and SampleStream.FLAG_PEEK == 0) { queue.removeFirst(); lock.notifyAll() }
            C.RESULT_BUFFER_READ
        }
    }
}
