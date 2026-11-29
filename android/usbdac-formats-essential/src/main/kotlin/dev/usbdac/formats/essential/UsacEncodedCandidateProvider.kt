package dev.usbdac.formats.essential

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SampleStream
import dev.usbdac.player.EncodedPcmOccurrenceStream
import dev.usbdac.player.EncodedPcmAdmission
import dev.usbdac.player.EncodedPcmCandidate
import dev.usbdac.player.EncodedPcmCandidateProvider
import dev.usbdac.player.EncodedPcmOwnedStream
import dev.usbdac.player.PlaybackRetirementRegistry
import dev.usbdac.player.PlaybackRouteSnapshot
import dev.usbdac.player.UsacEncodedStreamAuthority
import dev.usbdac.player.EncodedPcmLifecycleOwner
import java.util.IdentityHashMap

/** Optional candidate. No decoder or output is created during query or admission. */
@UnstableApi
internal class UsacEncodedCandidateProvider : EncodedPcmCandidateProvider {
    private data class Binding(val format: Format, val stream: SampleStream, val authority: UsacEncodedStreamAuthority,
                               val period: MediaSource.MediaPeriodId, val epoch: Long, val occurrence: dev.usbdac.media3.NativePcmOccurrence)
    private val pending = IdentityHashMap<EncodedPcmAdmission.Accepted, Binding>()
    @Volatile private var lifecycleOwner: EncodedPcmLifecycleOwner? = null
    @Synchronized override fun bindEncodedPcmLifecycle(owner: EncodedPcmLifecycleOwner): Boolean {
        if (!owner.isCurrent() || (lifecycleOwner != null && lifecycleOwner !== owner)) return false
        lifecycleOwner = owner; return true
    }
    @Synchronized override fun releaseEncodedPcmLifecycle(owner: EncodedPcmLifecycleOwner) {
        if (lifecycleOwner === owner) { pending.clear(); lifecycleOwner = null }
    }
    override fun queryEncodedPcm(format: Format, route: PlaybackRouteSnapshot): EncodedPcmCandidate? {
        if (lifecycleOwner?.isCurrent() != true) return null
        if (!route.permitsEncodedPcmCandidate || format.sampleMimeType != "audio/mp4a-latm" ||
            format.drmInitData != null || format.cryptoType != C.CRYPTO_TYPE_NONE || format.initializationData.size != 1) return null
        val asc = format.initializationData[0]
        if (asc.size !in 2..1048576 || asc[0].toInt() and 0xf8 != 0xf8 ||
            (((asc[0].toInt() and 7) shl 3) or ((asc[1].toInt() and 255) ushr 5)) != 10) return null
        val profile = UsacMetadataFreeProfile.inspect(asc) ?: return null
        return EncodedPcmCandidate("libxaac-usac", profile.requestedIdentity)
    }
    @Synchronized override fun admitEncodedPcm(candidate: EncodedPcmCandidate, format: Format, stream: SampleStream,
        periodId: MediaSource.MediaPeriodId, route: PlaybackRouteSnapshot, epoch: Long): EncodedPcmAdmission {
        if (candidate != queryEncodedPcm(format, route)) return EncodedPcmAdmission.Unavailable("USAC candidate or route changed")
        val owned = stream as? EncodedPcmOwnedStream ?: return EncodedPcmAdmission.Unavailable("USAC source authority unavailable")
        val authority = owned.encodedAuthority as? UsacEncodedStreamAuthority
            ?: return EncodedPcmAdmission.Unavailable("USAC AU ledger unavailable")
        val receipt = authority.receipt
        val occurrence = (stream as? EncodedPcmOccurrenceStream)?.encodedPcmOccurrence()
            ?: return EncodedPcmAdmission.Unavailable("USAC occurrence unavailable")
        if (occurrence.periodId != periodId || pending.size >= 32 ||
            UsacEncodedPcmInput.admit(format, stream, authority, epoch, 0, null) == null ||
            authority.receipt !== receipt || !receipt.isCurrent())
            return EncodedPcmAdmission.Unavailable("USAC source or restart proof unavailable")
        val result = EncodedPcmAdmission.Accepted(candidate, receipt, route.revision, route.intentGeneration)
        pending[result] = Binding(format, stream, authority, periodId, epoch, occurrence)
        return result
    }
    @Synchronized override fun createEncodedPcmRenderer(admission: EncodedPcmAdmission.Accepted, sink: AudioSink,
        retirement: PlaybackRetirementRegistry?): Renderer {
        val binding = pending.remove(admission) ?: throw IllegalStateException("USAC admission expired")
        check(lifecycleOwner?.isCurrent() == true)
        check(admission.source === binding.authority.receipt && admission.source.isCurrent())
        check((binding.stream as? EncodedPcmOccurrenceStream)?.encodedPcmOccurrence() == binding.occurrence)
        return UsacEncodedRenderer(binding.format, binding.stream, binding.authority, binding.period, binding.epoch, binding.occurrence, sink, retirement)
    }
    @Synchronized override fun discardEncodedPcmAdmission(admission: EncodedPcmAdmission.Accepted) {
        pending.remove(admission)
    }
}
