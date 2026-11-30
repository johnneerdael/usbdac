package dev.usbdac.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.exoplayer.source.MediaSource
import java.security.MessageDigest

/** Opaque core-owned source/period evidence, exposed only by a successfully admitted sample stream. */
class IecAdmittedSource internal constructor(val contentId: String, val uriSha256: String,
    val periodUid: Any, val windowSequence: Long) {
    internal fun forStream()=IecAdmittedSource(contentId,uriSha256,periodUid,windowSequence)
    private var serial=0L
    private var consumed=0L
    private var sample: Pair<String,Long>?=null
    private var eos=false
    @Synchronized internal fun record(data: java.nio.ByteBuffer, ptsUs: Long, start: Int = 0) {
        val end = data.position()
        if (start < 0 || end < start || end > data.limit()) { sample=null; return }
        val bytes=data.duplicate().apply { position(start); limit(end) }
        if(bytes.remaining() !in 8..24568 || serial==Long.MAX_VALUE) { sample=null; return }
        val digest=MessageDigest.getInstance("SHA-256").apply { update(bytes) }.digest()
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        serial++; sample=digest to ptsUs; eos=false
    }
    @Synchronized internal fun invalidate() { sample=null }
    @Synchronized internal fun recordEnd() { sample=null; eos=true }
    @Synchronized internal fun matches(digest: String, ptsUs: Long): Boolean = serial>consumed && sample==(digest to ptsUs)
    @Synchronized internal fun consume(digest: String, ptsUs: Long): Boolean {
        if(!matches(digest,ptsUs)) return false
        consumed=serial; return true
    }
    @Synchronized internal fun observedEnd()=eos
}
interface IecAdmittedSampleStream { fun iecAdmittedSource(): IecAdmittedSource? }
/** Core binding of one actual wrapped stream's child UID to Media3's outer UID namespace. */
class IecOccurrenceBinding internal constructor(internal val stream: IecAdmittedSampleStream,
    val admission: IecAdmittedSource, val outerPeriodUid: Any, val windowSequence: Long, val generation: Long)
internal class IecSourceOrigin(private val request: IecRequest, private val uriSha256: String) {
    fun period(id: MediaSource.MediaPeriodId): IecAdmittedSource? {
        if(id.windowSequenceNumber==C.INDEX_UNSET.toLong()) return null
        if(request.contentUriSha256==null || request.contentUriSha256!=uriSha256) return null
        return IecAdmittedSource(request.contentId,uriSha256,id.periodUid,id.windowSequenceNumber)
    }
    companion object {
        fun from(request: IecRequest,uri: Uri): IecSourceOrigin {
            val hash=MessageDigest.getInstance("SHA-256").digest(uri.toString().toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it.toInt() and 255) }
            return IecSourceOrigin(request,hash)
        }
    }
}

/** Captured from the actual MediaItem URI, before any host IEC request exists. */
internal class ConfiguredIecSourceIdentity private constructor(internal val uriSha256: String,
    private val childPeriod: MediaSource.MediaPeriodId) {
    internal val contentId: String = java.util.UUID.randomUUID().toString()
    fun admit(request: IecRequest, outer: MediaSource.MediaPeriodId): IecAdmittedSource? {
        if (request.contentId != contentId || request.contentUriSha256 != uriSha256 || childPeriod.windowSequenceNumber != outer.windowSequenceNumber ||
            outer.windowSequenceNumber == C.INDEX_UNSET.toLong()) return null
        return IecAdmittedSource(request.contentId, uriSha256, childPeriod.periodUid, childPeriod.windowSequenceNumber)
    }
    companion object {
        fun capture(uri: Uri, period: MediaSource.MediaPeriodId): ConfiguredIecSourceIdentity {
            val hash = MessageDigest.getInstance("SHA-256").digest(uri.toString().toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it.toInt() and 255) }
            return ConfiguredIecSourceIdentity(hash, period)
        }
    }
}

/** Library-issued identity for one admitted source stream and selected occurrence. */
class ConfiguredIecSourceReference internal constructor(internal val stream: AdmittedSampleStream,
    internal val period: MediaSource.MediaPeriodId, internal val sourceEpoch: Long,
    internal val binding: PlatformDrmSelectedVisitTracker.StreamBinding,
    val contentId: String, val contentUriSha256: String)
