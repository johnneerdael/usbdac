package dev.usbdac.player

import android.content.Context
import android.os.Handler
import androidx.annotation.RestrictTo
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi

/** Core issues authority only for the selected stream, reviewed transport and live route. */
@UnstableApi
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
class ConfiguredIecFactory(context: Context, policy: CustomIecPolicy, private val handler: Handler,
    private val stableRoute: () -> IecStableRoute?) {
    private val app = context.applicationContext
    private val policyState = java.util.concurrent.atomic.AtomicReference(policy.copy(codecs = java.util.Collections.unmodifiableSet(policy.codecs.toSet())))
    private data class Prospective(val request: IecRequest, val monitor: IecRouteMonitor)
    private val prospective = mutableMapOf<IecCodec, Prospective>()
    private data class UnresolvedAdmission(val component: ConfiguredIecRetirementComponent,
        val source: IecSourceCoordinator?, val monitor: IecRouteMonitor, val stream: AdmittedSampleStream?, val failure: Throwable?)
    private val unresolved = mutableListOf<UnresolvedAdmission>()
    @Synchronized fun prospective(request: IecRequest): Boolean {
        if (request.purpose != IecPurpose.CONFIRMED_PLAYBACK || !policyState.get().enabled) return false
        val previous = prospective[request.codec]
        val record = if (previous != null && previous.request == request) previous else {
            if (previous != null) { previous.monitor.close(); if (!previous.monitor.retirementProved()) return false }
            val monitor = try { IecRouteMonitor(app, request, { policyState.get() }, stableRoute, handler) } catch (_: Exception) { return false }
            Prospective(request, monitor).also { prospective[request.codec] = it }
        }
        return try {
            record.monitor.refresh()
            IecCoreAuthority.prospective(EnginePolicy(policyState.get()), request, android.os.SystemClock.elapsedRealtime(), record.monitor.snapshot())
            true
        } catch (_: Exception) { false }
    }
    @Synchronized fun canAdmit(): Boolean = unresolved.size < 64
    @Synchronized fun revoke() { policyState.updateAndGet { it.copy(enabled = false) } }
    @Synchronized fun close() {
        var failure: Throwable? = null
        val iterator = prospective.entries.iterator()
        while (iterator.hasNext()) {
            val value = iterator.next().value
            try {
                value.monitor.close()
                if (!value.monitor.retirementProved()) throw IllegalStateException("IEC monitor retirement unresolved")
                iterator.remove()
            } catch (error: Throwable) { if (failure == null) failure = error else failure?.addSuppressed(error) }
        }
        val unresolvedIterator = unresolved.iterator()
        while (unresolvedIterator.hasNext()) {
            val value = unresolvedIterator.next()
            var itemFailure: Throwable? = null
            fun remember(error: Throwable) { if (itemFailure == null) itemFailure = error else itemFailure?.addSuppressed(error) }
            try { value.component.close() } catch (error: Throwable) { remember(error) }
            try { value.source?.close() } catch (error: Throwable) { remember(error) }
            try { value.monitor.close() } catch (error: Throwable) { remember(error) }
            try { value.stream?.detachConfiguredIec() } catch (error: Throwable) { remember(error) }
            if (!value.component.retirementProved() || !value.monitor.retirementProved()) remember(IllegalStateException("IEC admission cleanup unresolved"))
            if (itemFailure == null) unresolvedIterator.remove()
            else if (failure == null) failure = itemFailure else failure?.addSuppressed(checkNotNull(itemFailure))
        }
        failure?.let { throw it }
    }

    fun admit(admission: ConfiguredOutputAdmission, reference: ConfiguredIecSourceReference,
        component: ConfiguredIecRetirementComponent): ConfiguredOutputDecision {
        if (!component.claimConfiguredOwner()) return ConfiguredOutputDecision.Unavailable("iec_component_in_use")
        if (!canAdmit()) { try { component.close() } catch (_: Throwable) { }; return ConfiguredOutputDecision.Unavailable("iec_cleanup_unresolved") }
        val request = component.iecRequest
        if (!admission.isCurrent() || admission.stream !== reference.stream || admission.period != reference.period ||
            request.purpose != IecPurpose.CONFIRMED_PLAYBACK || request.routeGeneration != admission.routeGeneration ||
            request.contentId != reference.contentId || request.contentUriSha256 != reference.contentUriSha256 ||
            (request.codec == IecCodec.AC3 && admission.format.sampleMimeType != MimeTypes.AUDIO_AC3) ||
            (request.codec == IecCodec.EAC3_BASE && admission.format.sampleMimeType != MimeTypes.AUDIO_E_AC3))
            return try { component.close(); ConfiguredOutputDecision.Unavailable("iec_source_or_policy_mismatch") }
            catch (_: Exception) { ConfiguredOutputDecision.Unavailable("iec_cleanup_unresolved") }
        val monitor = try { IecRouteMonitor(app, request, { policyState.get() }, stableRoute, handler) }
            catch (_: Exception) { try { component.close() } catch (_: Exception) { }; return ConfiguredOutputDecision.Unavailable("iec_cleanup_unresolved") }
        var source: IecSourceCoordinator? = null
        var attached = false
        var cleanupFailure: Throwable? = null
        fun remember(failure: Throwable) { if (cleanupFailure == null) cleanupFailure = failure else cleanupFailure?.addSuppressed(failure) }
        fun cleanup(): Boolean {
            try { component.close() } catch (failure: Throwable) { remember(failure) }
            try { source?.close() } catch (failure: Throwable) { remember(failure) }
            try { monitor.close() } catch (failure: Throwable) { remember(failure) }
            if (attached) try { reference.stream.detachConfiguredIec() } catch (failure: Throwable) { remember(failure) }
            if (!monitor.retirementProved() || !component.retirementProved()) remember(IllegalStateException("IEC cleanup proof unavailable"))
            if (cleanupFailure != null) synchronized(this@ConfiguredIecFactory) {
                unresolved.add(UnresolvedAdmission(component, source, monitor, if (attached) reference.stream else null, cleanupFailure))
            }
            return cleanupFailure == null
        }
        try {
            val authority = IecCoreAuthority.issue(EnginePolicy(policyState.get()), request, android.os.SystemClock.elapsedRealtime(), { monitor.refresh() }, monitor::snapshot)
            if (!admission.isCurrent() || !reference.stream.attachConfiguredIec(reference, request)) {
                return ConfiguredOutputDecision.Unavailable(if (cleanup()) "iec_source_expired" else "iec_cleanup_unresolved")
            }
            attached = true
            source = IecSourceCoordinator(IecLifecycle(authority))
            component.bindCore(authority, checkNotNull(source))
        } catch (failure: Throwable) {
            val cleaned = cleanup()
            cleanupFailure?.let { if (it !== failure) failure.addSuppressed(it) }
            if (failure is Error) throw failure
            return ConfiguredOutputDecision.Unavailable(if (cleaned) "iec_authorization_unavailable" else "iec_cleanup_unresolved")
        }
        return ConfiguredOutputDecision.Prepared(CoreConfiguredIecLeg(component, checkNotNull(source), monitor, reference.stream))
    }
}

internal class CoreConfiguredIecLeg(override val component: ConfiguredIecRetirementComponent,
    private val source: IecSourceCoordinator, private val monitor: IecRouteMonitor,
    private val stream: AdmittedSampleStream) : ConfiguredOutputLeg {
    override val isIec = true
    private var closed = false
    internal fun bindBridge(bridge: RouterDigitalLeaseBridge) { source.bindRouter(bridge) }
    @Synchronized override fun retirementProved() = closed && monitor.retirementProved() && component.retirementProved()
    override fun onRetirementProved(callback: () -> Unit) = component.onRetirementProved { if (retirementProved()) callback() }
    @Synchronized override fun close() {
        if (closed) return
        closed = true
        var first: Throwable? = null
        try { component.close() } catch (failure: Throwable) { first = failure }
        try { source.close() } catch (failure: Throwable) { if (first == null) first = failure else first.addSuppressed(failure) }
        try { monitor.close() } catch (failure: Throwable) { if (first == null) first = failure else first.addSuppressed(failure) }
        try { stream.detachConfiguredIec() } catch (failure: Throwable) { if (first == null) first = failure else first.addSuppressed(failure) }
        first?.let { throw it }
    }
}
