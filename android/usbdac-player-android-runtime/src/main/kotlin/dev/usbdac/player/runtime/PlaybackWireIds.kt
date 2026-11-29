package dev.usbdac.player.runtime

internal object PlaybackWireIds {
    const val MAJOR = 1; const val MINOR = 5
    const val CREATE = 1; const val SET_URI = 2; const val PREPARE = 3
    const val PLAY = 4; const val PAUSE = 5; const val STOP = 6; const val SEEK_MS = 7; const val CREATE_SELECTED = 8; const val CREATE_STANDARD = 9; const val SET_TYPED_SOURCE = 10; const val CREATE_DSD_STANDARD = 11
    const val BUILT = 1; const val STATE = 2; const val ERROR = 3; const val SELECTED = 4; const val OUTPUT_ERROR = 5; const val DSD_EVIDENCE = 6; const val SELECTED_CLEAR = 7; const val DSD_CONVERSION = 8
    const val CREATE_PLATFORM_DRM = 12
    const val PLATFORM_DRM_REPORT = 9
    const val PLATFORM_RESTART_FAILURE = 10
    // Reserved 1.6 identifiers; MINOR remains 5 until the complete runtime lane is available.
    const val CONFIGURED_MINOR = 6
    const val CREATE_CONFIGURED = 13; const val SET_PLAYER_GAIN = 14; const val SET_PLAYER_MUTE = 15
    const val SET_DEVICE_LEVEL = 16; const val SET_DEVICE_MUTE = 17; const val REVOKE_CUSTOM_IEC = 18
    const val CONFIGURED_CAPABILITIES = 11; const val DIGITAL_REPORT = 12
    const val CONTROL_RESULT = 13; const val PLATFORM_DRM_VISIT_DETAIL = 14; const val CONFIGURED_SIGNAL_SNAPSHOT = 15
    const val SUCCEEDED = 1; const val FAILED = 2; const val UNRESOLVED = 3
    const val ACK = 0; const val DUPLICATE = 1; const val STALE = 2
    const val EMPTY_ABORTED = 3
    const val INVALID = -1; const val UNAVAILABLE = -2; const val OVERFLOW = -3
    const val NOT_BUILT = -4; const val BRIDGE_FAILED = -5
    const val MAX_COMMAND_BYTES = 65536; const val MAX_URI_BYTES = 32768
    const val MAX_COMMANDS = 64
}
