package dev.usbdac.player.digital

import dev.usbdac.player.GuardedRouteState

/** Stock adapter around the shared generation-bound route decisions. */
internal class RouteGate(plan: DigitalPlaybackPlan, currentGeneration: () -> Long, deadlineMs: Long = 200) {
    enum class Decision { ALLOW, WAIT, FAIL }
    private val state=GuardedRouteState(plan.route.requested,plan.confirmation==RouteConfirmation.STRICT_BEFORE_PAYLOAD,
        currentGeneration,plan.generation,DigitalFailure.ROUTE_INVALIDATED,DigitalFailure.ROUTE_MISMATCH,DigitalFailure.ROUTE_UNVERIFIED,deadlineMs)
    val failure get()=state.failure
    val confirmedAtMs get()=state.confirmedAtMs
    val invalidatedAtMs get()=state.invalidatedAtMs
    val acceptedBytes get()=state.acceptedBytes
    fun play(nowMs: Long)=state.play(nowMs)
    fun pause()=state.pause()
    fun fail(reason: DigitalFailure,nowMs: Long)=state.fail(reason,nowMs)
    fun check(observed: DigitalDeviceIdentity?,nowMs: Long)=when(state.check(observed,nowMs)) {
        GuardedRouteState.Decision.ALLOW -> Decision.ALLOW
        GuardedRouteState.Decision.WAIT -> Decision.WAIT
        GuardedRouteState.Decision.FAIL -> Decision.FAIL
    }
    fun isConfirmed()=state.isConfirmed()
    fun accepted(bytes: Int)=state.accepted(bytes)
}
