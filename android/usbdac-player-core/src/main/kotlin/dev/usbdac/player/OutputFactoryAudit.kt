package dev.usbdac.player

import dev.usbdac.media3.OutputSource

/** Per-player guard bound to the exact trusted supplied target and component instance. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class OutputFactoryAudit private constructor(val runToken: String, private val expectedSource: OutputSource,
    private val expectedNativeComponent: PlaybackExtension?, private val coverageId: String) {
    enum class Factory { SUPPLIED_PCM, ANDROID_AUDIO_OUTPUT, SDK_SELECTOR, DIGITAL_OUTPUT }
    data class Snapshot(val runToken: String, val suppliedPcmFactories: Int, val forbiddenAttempts: Int,
        val compositionVerified: Boolean, val nativeCoverage: String?, val physicalCreationEvidence: String, val events: List<String>)
    private val events = mutableListOf<String>()
    private var supplied = 0
    private var forbidden = 0
    private var verified = false
    private var bindingVerified = false
    private fun complete(): Boolean = verified && (expectedNativeComponent !is PlayerScopedPlaybackExtension || bindingVerified)
    @Synchronized fun verifyComposition(source: OutputSource?, nativeComponent: PlaybackExtension?) {
        check(events.size < 128) { "Output audit event limit" }
        if (source !== expectedSource || nativeComponent !== expectedNativeComponent) {
            events += "composition-mismatch"
            throw IllegalStateException("Uncovered output composition")
        }
        verified = true; bindingVerified = false; events += "trusted-composition-identity-verified"
    }
    /** Builder supplies the binding it just obtained from the already trusted specification. */
    @Synchronized fun verifyBoundComposition(specification: PlaybackExtension, binding: PlayerExtensionBinding, actual: PlaybackExtension) {
        check(events.size < 128 && verified && expectedNativeComponent === specification &&
            specification is PlayerScopedPlaybackExtension && binding.extension === actual) { "Uncovered player-scoped native binding" }
        bindingVerified = true
        events += "trusted-player-binding-identity-verified"
    }
    @Synchronized fun beforeFactory(factory: Factory) {
        check(events.size < 128) { "Output audit event limit" }
        if (factory != Factory.SUPPLIED_PCM) {
            forbidden++; events += "blocked:${factory.name}"
            throw IllegalStateException("Forbidden output factory: $factory")
        }
        check(complete()) { "Output composition was not verified" }
        supplied++; events += "allowed:${factory.name}"
    }
    @Synchronized fun snapshot() = Snapshot(runToken, supplied, forbidden, complete(),
        if (complete() && expectedNativeComponent != null) coverageId else null, "guarded_before_factory", events.toList())
    companion object {
        fun silentSuppliedPcm(runToken: String, expectedSource: OutputSource, expectedNativeComponent: PlaybackExtension?, coverageId: String): OutputFactoryAudit {
            require(runToken.isNotBlank() && runToken.length <= 128 && coverageId.isNotBlank() && coverageId.length <= 128)
            return OutputFactoryAudit(runToken, expectedSource, expectedNativeComponent, coverageId)
        }
    }
}
