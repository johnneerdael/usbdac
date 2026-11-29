package dev.usbdac.player

import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.source.MediaSource

/** Owns one admitted alternate until it is consumed or explicitly discarded. */
@OptIn(UnstableApi::class)
internal class EncodedPcmCandidateLifecycle private constructor(
    private val provider: EncodedPcmCandidateProvider,
    private val routes: PlaybackRouteProvider,
    private val route: PlaybackRouteSnapshot,
    private val replay: ReplaySampleStream,
    private val authority: EncodedSourceStreamAuthority,
    private val format: Format,
    private val candidate: EncodedPcmCandidate,
    private val epoch: Long,
    private var admitted: EncodedPcmAdmission.Accepted?,
    val period: MediaSource.MediaPeriodId,
) {
    enum class Evidence { READY, WAITING, UNAVAILABLE }
    sealed interface Result {
        data object Waiting : Result
        data object Unavailable : Result
        data class Created(val renderer: Renderer) : Result
    }
    private var terminal = false
    private var outputWaitStartedNs: Long? = null
    var unavailableReason: String? = null
        private set
    val admission: EncodedPcmAdmission.Accepted get() = checkNotNull(admitted)
    fun routeIsCurrent(): Boolean = route.permitsEncodedPcmCandidate && routes.commitIfCurrent(route)

    fun armPlatform(renderer: LayoutMediaCodecAudioRenderer): LayoutMediaCodecAudioRenderer.EncodedPlatformAdmission =
        if (terminal) LayoutMediaCodecAudioRenderer.EncodedPlatformAdmission.UNAVAILABLE
        else admitted?.let { renderer.preparePlatformAttempt(format, it, route, routes) }
            ?: renderer.preparePlatformProspect(format, authority.receipt, route, routes)

    /** Platform success, invalidation, cancellation and abandoned plans all end here. */
    fun discard() {
        if (terminal) return
        terminal = true
        admitted?.let(provider::discardEncodedPcmAdmission)
    }

    /** Caller supplies evidence from the selected visit and actual retired predecessor lease. */
    fun createAlternate(sink: AudioSink, retirement: PlaybackRetirementRegistry?, platformUnavailableAtUntouchedStart: Boolean,
        exactSelectionAndProvenZero: () -> Evidence, predecessorRetired: () -> Evidence,
        commitNativeAttempt: () -> Boolean, configuredOutputDeadline: Boolean = false): Result {
        if (terminal) return Result.Unavailable
        if (!route.permitsEncodedPcmCandidate ||
            !routes.commitIfCurrent(route) || !authority.receipt.clear || !authority.receipt.isCurrent() ||
            (admitted != null && admission.source !== authority.receipt)) {
            discard()
            return Result.Unavailable
        }
        val selection = exactSelectionAndProvenZero()
        val predecessor = predecessorRetired()
        if (selection == Evidence.UNAVAILABLE || predecessor == Evidence.UNAVAILABLE) { discard(); return Result.Unavailable }
        if (selection == Evidence.WAITING || predecessor == Evidence.WAITING) return Result.Waiting
        if (admitted == null) {
            if (authority !is Eac3EncodedStreamAuthority || !replay.transferToEac3Preparation()) { discard(); return Result.Unavailable }
            when (val readiness = replay.prepareEac3Step(1, 221184)) {
                is Eac3SourceReadiness.Waiting -> return Result.Waiting
                is Eac3SourceReadiness.Unavailable -> {
                    unavailableReason = readiness.reason
                    replay.deliverPreparedPrefix(); discard(); return Result.Unavailable
                }
                is Eac3SourceReadiness.Ready -> Unit
            }
            val actual = provider.admitEncodedPcm(candidate, format, replay, period, route, epoch) as? EncodedPcmAdmission.Accepted
            if (actual == null || actual.source !== authority.receipt || actual.routeRevision != route.revision ||
                actual.intentGeneration != route.intentGeneration || !actual.source.isCurrent() || !routes.commitIfCurrent(route)) {
                actual?.let(provider::discardEncodedPcmAdmission)
                unavailableReason = "eac3_native_admission_unavailable"
                replay.deliverPreparedPrefix(); discard(); return Result.Unavailable
            }
            admitted = actual
        }
        fun outputUnavailable(reason: String): Result {
            unavailableReason = reason
            if (authority is Eac3EncodedStreamAuthority && format.sampleMimeType in setOf("audio/eac3", "audio/eac3-joc"))
                replay.deliverPreparedPrefix()
            discard()
            return Result.Unavailable
        }
        fun outputCapability(): Result? {
            val result = try { provider.queryEncodedPcmOutput(admission, sink) }
                catch (_: RuntimeException) { return outputUnavailable("eac3_output_capability_query_failed") }
                catch (_: LinkageError) { return outputUnavailable("eac3_output_capability_query_failed") }
            return when (result) {
                EncodedPcmOutputCapability.Available -> null
                EncodedPcmOutputCapability.Waiting -> {
                    if (!configuredOutputDeadline) return if (!replay.eac3PreparationDeadlineExpired()) Result.Waiting
                        else outputUnavailable("eac3_output_capability_deadline")
                    val now = System.nanoTime()
                    val start = outputWaitStartedNs ?: now.also { outputWaitStartedNs = it }
                    if (now - start < CONFIGURED_OUTPUT_SUPPORT_TIMEOUT_NS) Result.Waiting
                    else outputUnavailable("output_capability_deadline")
                }
                is EncodedPcmOutputCapability.Unavailable -> outputUnavailable(result.reason)
            }
        }
        outputCapability()?.let { return it }
        if (!routeIsCurrent() || admission.source !== authority.receipt || !admission.source.isCurrent()) {
            return outputUnavailable("eac3_source_or_route_changed")
        }
        outputCapability()?.let { return it }
        val untouched = platformUnavailableAtUntouchedStart && replay.canStartUntouched(admission, authority, format)
        if (!untouched && !replay.beginReplay(admission, authority)) { discard(); return Result.Unavailable }
        if (!commitNativeAttempt()) { discard(); return Result.Unavailable }
        return try {
            val renderer = provider.createEncodedPcmRenderer(admission, sink, retirement)
            terminal = true
            Result.Created(renderer)
        } catch (failure: Throwable) {
            discard()
            throw failure
        }
    }

    companion object {
        private const val CONFIGURED_OUTPUT_SUPPORT_TIMEOUT_NS = 5_000_000_000L
        /** The caller has already chosen this exact stream and platform-first PCM route. */
        fun prepare(provider: EncodedPcmCandidateProvider, routes: PlaybackRouteProvider,
            format: Format, replay: ReplaySampleStream, period: MediaSource.MediaPeriodId,
            epoch: Long): EncodedPcmCandidateLifecycle? {
            val route = routes.appliedRoute()
            if (format.drmInitData != null || format.cryptoType != androidx.media3.common.C.CRYPTO_TYPE_NONE ||
                !route.permitsEncodedPcmCandidate || !routes.commitIfCurrent(route)) return null
            val authority = replay.encodedAuthority
            if (!authority.receipt.clear || !authority.receipt.isCurrent() || !authority.ownsStream(replay)) return null
            val candidate = provider.queryEncodedPcm(format, route) ?: return null
            val admission = if (authority is Eac3EncodedStreamAuthority && format.sampleMimeType in setOf("audio/eac3", "audio/eac3-joc")) {
                if (authority.captureInitialCheckpoint(replay) == null) return null
                null
            } else {
                val accepted = provider.admitEncodedPcm(candidate, format, replay, period, route, epoch)
                    as? EncodedPcmAdmission.Accepted ?: return null
                if (accepted.source !== authority.receipt || accepted.routeRevision != route.revision ||
                    accepted.intentGeneration != route.intentGeneration || !accepted.source.isCurrent() || !routes.commitIfCurrent(route)) {
                    provider.discardEncodedPcmAdmission(accepted)
                    return null
                }
                accepted
            }
            return EncodedPcmCandidateLifecycle(provider, routes, route, replay, authority, format, candidate, epoch, admission, period)
        }
    }
}
