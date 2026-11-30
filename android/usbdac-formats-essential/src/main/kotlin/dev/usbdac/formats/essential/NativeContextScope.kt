package dev.usbdac.formats.essential

/** Per-prepared-source registry binding; never global and never shared across Players. */
internal class NativeContextScope : dev.usbdac.player.PlaybackRetirementRegistryConsumer {
    @Volatile var registry: dev.usbdac.player.PlaybackRetirementRegistry? = null; private set
    @Synchronized override fun bindPlaybackRetirement(registry: dev.usbdac.player.PlaybackRetirementRegistry) {
        check(this.registry == null || this.registry === registry) { "Native source already bound" }
        this.registry = registry
    }
}
