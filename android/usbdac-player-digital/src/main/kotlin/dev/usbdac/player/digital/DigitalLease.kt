package dev.usbdac.player.digital

import java.util.concurrent.atomic.AtomicLong
import dev.usbdac.player.DigitalOutputLeaseAttempt

/** Core router owns the actual exclusive lease and its async-retirement barrier. */
interface DigitalLeaseBridge {
    fun acquire(planGeneration: Long, openToken: Long): DigitalOutputLeaseAttempt
    fun isRetiring(planGeneration: Long): Boolean
    fun isRetiring(planGeneration: Long, openToken: Long): Boolean = false
    fun beginRetirement(planGeneration: Long, openToken: Long)
    fun onReleased(planGeneration: Long, openToken: Long)
    fun abandonUnopened(planGeneration: Long, openToken: Long)
    fun isCurrent(planGeneration: Long, openToken: Long): Boolean
}

/** Each open gets a distinct token, even when the frozen plan generation is unchanged. */
class DigitalLease(private val bridge: DigitalLeaseBridge) {
    private companion object { val sequence = AtomicLong() }
    sealed interface Acquisition {
        data class Acquired(val token: Long) : Acquisition
        data object WaitingRetirement : Acquisition
        data object Unavailable : Acquisition
    }
    fun acquire(generation: Long): Acquisition {
        val token = sequence.incrementAndGet()
        return when (bridge.acquire(generation, token)) {
            DigitalOutputLeaseAttempt.ACQUIRED -> Acquisition.Acquired(token)
            DigitalOutputLeaseAttempt.WAITING_RETIREMENT -> Acquisition.WaitingRetirement
            DigitalOutputLeaseAttempt.UNAVAILABLE -> Acquisition.Unavailable
        }
    }
    fun isRetiring(generation: Long) = bridge.isRetiring(generation)
    fun isRetiring(generation: Long, token: Long) = bridge.isRetiring(generation, token)
    fun beginRetirement(generation: Long, token: Long) = bridge.beginRetirement(generation, token)
    fun released(generation: Long, token: Long) = bridge.onReleased(generation, token)
    fun abandonUnopened(generation: Long, token: Long) = bridge.abandonUnopened(generation, token)
    fun isCurrent(generation: Long, token: Long) = bridge.isCurrent(generation, token)
}
