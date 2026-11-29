package dev.usbdac.player

/** A normal-platform retry could not complete; the original platform failure is retained. */
data class PlatformRestartFailure(val reason: Reason, val originalCause: Throwable) {
    enum class Reason {
        OUTPUT_RETIREMENT_UNAVAILABLE, OUTPUT_RETIREMENT_DEADLINE, STOP_DISPATCH_UNAVAILABLE,
        RESOURCE_RETIREMENT_UNAVAILABLE, DECODER_RETIREMENT_FAILED, RETIREMENT_DEADLINE,
        REBUILD_UNAVAILABLE, TRACK_RESTORATION_UNAVAILABLE, SOURCE_CONTINUATION_UNAVAILABLE, OTHER,
    }
}
