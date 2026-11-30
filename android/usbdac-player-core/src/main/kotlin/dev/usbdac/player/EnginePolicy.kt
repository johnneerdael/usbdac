package dev.usbdac.player

/** Immutable per-player policy. Custom IEC is not implemented in this milestone. */
data class CustomIecPolicy(val enabled: Boolean = false, val codecs: Set<String> = emptySet())
data class EnginePolicy(val customIec: CustomIecPolicy = CustomIecPolicy())
