package dev.usbdac.player.runtime

import androidx.media3.common.util.UnstableApi
import dev.usbdac.formats.archive.dsd.DsdTransportPlan

/** Implement on the host Application to bind Rust's explicit intent to one exact DAC. */
@UnstableApi
interface RustDsdTransportHost {
    fun createRustDsdTransportPlan(intent: RustDsdTransportIntent): DsdTransportPlan
}

enum class RustDsdTransportIntent { PRESERVE, NATIVE_ONLY, DOP_ONLY }
