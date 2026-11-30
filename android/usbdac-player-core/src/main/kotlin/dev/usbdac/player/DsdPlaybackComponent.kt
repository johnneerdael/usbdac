package dev.usbdac.player

import android.content.Context
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.Renderer

/** Optional exclusive original-DSD participant in the one audio router. */
@UnstableApi
interface DsdPlaybackComponent {
    fun isDsdFormat(format: Format): Boolean
    fun createDsdRenderer(context: Context, output: RoutedDsdOutput): Renderer
    /** True only after source worker, late opens and physical close have actually retired. */
    fun isDsdRendererRetired(renderer: Renderer): Boolean
}

/** Factory for an immutable activation bound to exactly one router lease token. */
@UnstableApi
interface RoutedDsdOutput { fun activation(): RoutedDsdActivation? }

@UnstableApi
interface RoutedDsdActivation {
    fun mayWrite(): Boolean
    fun reserveResource(): RoutedDsdResource?
    fun ownerRetired()
    /** Reports bytes accepted by this activation's physical output. */
    fun outputAccepted(bytes: Long) {}
}

/** Single-use callback for one actual opening resource. */
@UnstableApi
interface RoutedDsdResource { fun released() }

/** Optional Player binding used only by the built-in original-DSD component. */
@androidx.annotation.RestrictTo(androidx.annotation.RestrictTo.Scope.LIBRARY_GROUP)
interface PlayerDsdRolloverBinding {
    fun originalOpenScope(activationToken: Any): dev.usbdac.PlayerOriginalOpenScope? = null
    fun beforeOpen(planIdentity: Any, selector: dev.usbdac.OutputSelector, dac: dev.usbdac.DacDeviceInfo,
        policyRevision: Long, activationToken: Any): dev.usbdac.OutputSelector
    fun adoptOpened(selected: dev.usbdac.SelectedOutput, layout: dev.usbdac.SelectedDsdLayout, activationToken: Any)
    fun openFailed(failure: Throwable, cleanup: dev.usbdac.PlayerOpenCleanup, activationToken: Any)
    fun retireOpened(selected: dev.usbdac.SelectedOutput, terminal: Boolean, continuation: Boolean,
        activationToken: Any): kotlinx.coroutines.flow.StateFlow<dev.usbdac.UsbHostHandBack>
}

@androidx.annotation.RestrictTo(androidx.annotation.RestrictTo.Scope.LIBRARY_GROUP)
interface PlayerDsdBindingCarrier {
    val playerDsdBinding: PlayerDsdRolloverBinding?
    val playerDsdActivationToken: Any
    fun playerDsdHasSuccessor(): Boolean
}

internal class RouterDsdOutput(private val lease: SinkLease, private val binding: PlayerDsdRolloverBinding? = null) : RoutedDsdOutput {
    private var current: Pair<Long, RoutedDsdActivation>? = null
    @Synchronized fun bind(value: Long, accepted: (Long) -> Unit = {}, hasSuccessor: () -> Boolean = { false }) {
        check(current == null)
        val activation = object : RoutedDsdActivation, PlayerDsdBindingCarrier {
            override val playerDsdBinding: PlayerDsdRolloverBinding? get() = binding
            override val playerDsdActivationToken: Any = Any()
            override fun playerDsdHasSuccessor(): Boolean = hasSuccessor()
            override fun mayWrite() = lease.mayWrite(value)
            override fun reserveResource(): RoutedDsdResource? {
                if (!lease.resourceOpened(value)) return null
                return object : RoutedDsdResource {
                    private val done = java.util.concurrent.atomic.AtomicBoolean(false)
                    override fun released() { if (done.compareAndSet(false, true)) lease.resourceReleased(value) }
                }
            }
            override fun ownerRetired() = lease.ownerRetired(value)
            override fun outputAccepted(bytes: Long) { if (bytes > 0) accepted(bytes) }
        }
        current = value to activation
    }
    @Synchronized fun unbind(value: Long) { check(current?.first == value); current = null }
    @Synchronized override fun activation(): RoutedDsdActivation? = current?.second
}
