package dev.usbdac.player

/** Preserve the construction failure while attempting every owned cleanup in order. */
internal fun cleanupFailedConstruction(original: Throwable, actions: List<() -> Unit>) {
    actions.forEach { action ->
        try { action() } catch (failure: Throwable) { if (failure !== original) original.addSuppressed(failure) }
    }
}
