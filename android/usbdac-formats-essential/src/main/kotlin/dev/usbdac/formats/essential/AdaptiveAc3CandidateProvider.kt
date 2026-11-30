package dev.usbdac.formats.essential

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SampleStream
import dev.usbdac.player.*
import java.util.IdentityHashMap
import java.util.UUID

/** Clear, source-authorized adaptive AC-3; platform and encoded routes keep precedence. */
@UnstableApi
internal class AdaptiveAc3CandidateProvider : EncodedPcmCandidateProvider {
    private data class Binding(val format: Format, val stream: SampleStream, val authority: EncodedSourceStreamAuthority,
        val period: MediaSource.MediaPeriodId, val epoch: Long, val occurrence: dev.usbdac.media3.NativePcmOccurrence)
    private val pending = IdentityHashMap<EncodedPcmAdmission.Accepted, Binding>()
    @Volatile private var lifecycle: EncodedPcmLifecycleOwner? = null
    @Synchronized override fun bindEncodedPcmLifecycle(owner: EncodedPcmLifecycleOwner): Boolean {
        if (!owner.isCurrent() || lifecycle != null && lifecycle !== owner) return false
        lifecycle = owner; return true
    }
    @Synchronized override fun releaseEncodedPcmLifecycle(owner: EncodedPcmLifecycleOwner) {
        if (lifecycle === owner) { pending.clear(); lifecycle = null }
    }
    override fun queryEncodedPcm(format: Format, route: PlaybackRouteSnapshot): EncodedPcmCandidate? {
        if (lifecycle?.isCurrent() != true || !route.permitsEncodedPcmCandidate || format.sampleMimeType !in setOf("audio/ac3", "audio/eac3", "audio/eac3-joc") ||
            format.drmInitData != null || format.cryptoType != C.CRYPTO_TYPE_NONE || format.encoderDelay != 0 || format.encoderPadding != 0) return null
        return if (format.sampleMimeType in setOf("audio/eac3", "audio/eac3-joc")) EncodedPcmCandidate("ffmpeg-adaptive-eac3", "eac3:source-clock:drc-disabled")
        else EncodedPcmCandidate("ffmpeg-adaptive-ac3", "ac3:source-clock:drc-disabled")
    }
    @Synchronized override fun admitEncodedPcm(candidate: EncodedPcmCandidate, format: Format, stream: SampleStream,
        periodId: MediaSource.MediaPeriodId, route: PlaybackRouteSnapshot, epoch: Long): EncodedPcmAdmission {
        if (candidate != queryEncodedPcm(format, route)) return EncodedPcmAdmission.Unavailable("AC-3 candidate changed")
        val authority = (stream as? EncodedPcmOwnedStream)?.encodedAuthority ?: return EncodedPcmAdmission.Unavailable("Adaptive source authority unavailable")
        val receipt = authority.receipt
        if (pending.size >= 32 || receipt.sourceKind !in setOf("hls", "dash") || !receipt.clear || !receipt.isCurrent() ||
            !authority.ownsStream(stream) || !authority.ownsInitialPosition(stream) || !authority.hasRequiredPreroll(format))
            return EncodedPcmAdmission.Unavailable("Adaptive representation or restart proof unavailable")
        if (format.sampleMimeType in setOf("audio/eac3", "audio/eac3-joc")) {
            if (receipt.sourceKind == "hls") return EncodedPcmAdmission.Unavailable("eac3_hls_receipt_lifetime_unavailable")
            val owned = authority as? Eac3EncodedStreamAuthority ?: return EncodedPcmAdmission.Unavailable("eac3_source_proof_unavailable")
            val first = owned.firstEac3AccessUnit(stream) ?: return EncodedPcmAdmission.Unavailable("eac3_first_au_unavailable")
            if (format.sampleMimeType == "audio/eac3-joc" && !first.proof.joc)
                return EncodedPcmAdmission.Unavailable("eac3_joc_metadata_unproven")
            val group = try { AdaptiveEac3AccessUnits.parse(first.bytes(), first.proof) }
                catch (_: java.io.IOException) { return EncodedPcmAdmission.Unavailable("eac3_group_unqualified") }
            if (group.dependentCount > 1 && receipt.sourceKind != "dash")
                return EncodedPcmAdmission.Unavailable("eac3_selected_source_receipt_unavailable")
        }
        val token = UUID.randomUUID().toString()
        val occurrence = dev.usbdac.media3.NativePcmOccurrence("adaptive-${if (format.sampleMimeType in setOf("audio/eac3", "audio/eac3-joc")) "eac3" else "ac3"}-$token", token, token, periodId, null, receipt.generation, 0)
        val result = EncodedPcmAdmission.Accepted(candidate, receipt, route.revision, route.intentGeneration)
        pending[result] = Binding(format, stream, authority, periodId, epoch, occurrence)
        return result
    }
    @Synchronized override fun queryEncodedPcmOutput(admission: EncodedPcmAdmission.Accepted, sink: AudioSink): EncodedPcmOutputCapability {
        val binding = pending[admission] ?: return EncodedPcmOutputCapability.Unavailable("eac3_admission_expired")
        if (binding.format.sampleMimeType !in setOf("audio/eac3", "audio/eac3-joc")) return EncodedPcmOutputCapability.Available
        if (lifecycle?.isCurrent() != true || !admission.source.isCurrent() || !binding.authority.ownsStream(binding.stream))
            return EncodedPcmOutputCapability.Unavailable("eac3_source_changed")
        val proof = (binding.authority as? Eac3EncodedStreamAuthority)?.firstEac3AccessUnit(binding.stream)
            ?: return EncodedPcmOutputCapability.Unavailable("eac3_first_au_unavailable")
        val group = try { AdaptiveEac3AccessUnits.parse(proof.bytes(), proof.proof) }
            catch (_: java.io.IOException) { return EncodedPcmOutputCapability.Unavailable("eac3_group_unqualified") }
        val ordered = group.slices.firstOrNull()?.lanes?.map { it.role }
            ?: return EncodedPcmOutputCapability.Unavailable("eac3_pcm_layout_unavailable")
        // Revision zero here is only a prospective geometry value; it is not a writable occurrence or receipt.
        val sourceLayout = dev.usbdac.media3.PcmLayoutDescriptor(ordered.mapIndexed { index, role -> dev.usbdac.CaptureChannel(index, role) },
            dev.usbdac.media3.PcmLayoutEvidence.EAC3_PRESENTATION, 0)
        val mask = dev.usbdac.media3.PcmLayouts.androidMask(sourceLayout)
        val layout = mask?.let { dev.usbdac.media3.PcmLayouts.fromAndroidMask(it, sourceLayout.evidence, sourceLayout.descriptorRevision) } ?: sourceLayout
        val pcm = Format.Builder().setSampleMimeType("audio/raw").setSampleRate(group.rate).setChannelCount(ordered.size)
            .setPcmEncoding(C.ENCODING_PCM_FLOAT).apply { mask?.let(::setChannelMask) }.build()
        return when ((sink as? dev.usbdac.media3.PlayerPcmOriginSink)?.queryOriginAdmission(pcm, layout,
            dev.usbdac.media3.NativePcmNumericKind.IEEE_FLOAT32, null) ?: dev.usbdac.media3.PlayerPcmOriginAdmission.UNAVAILABLE) {
            dev.usbdac.media3.PlayerPcmOriginAdmission.AVAILABLE -> EncodedPcmOutputCapability.Available
            dev.usbdac.media3.PlayerPcmOriginAdmission.WAITING -> EncodedPcmOutputCapability.Waiting
            dev.usbdac.media3.PlayerPcmOriginAdmission.UNAVAILABLE -> EncodedPcmOutputCapability.Unavailable("eac3_pcm_origin_output_unavailable")
        }
    }
    @Synchronized override fun createEncodedPcmRenderer(admission: EncodedPcmAdmission.Accepted, sink: AudioSink,
        retirement: PlaybackRetirementRegistry?): Renderer {
        val binding = pending.remove(admission) ?: throw IllegalStateException("Adaptive AC-3 admission expired")
        check(lifecycle?.isCurrent() == true && admission.source === binding.authority.receipt && admission.source.isCurrent() && binding.authority.ownsStream(binding.stream))
        return AdaptiveAc3Renderer(binding.format, binding.stream, binding.authority, binding.period, binding.epoch, binding.occurrence, sink, retirement)
    }
    @Synchronized override fun discardEncodedPcmAdmission(admission: EncodedPcmAdmission.Accepted) { pending.remove(admission) }
}
