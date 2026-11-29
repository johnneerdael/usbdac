package dev.usbdac.player

data class SignalPathReport(val outputMode: String, val description: String, val notice: String? = null,
    val sourceMime: String? = null, val outputPcmEncoding: Int? = null, val outputSampleRate: Int? = null,
    val selectedOutput: String? = null, val audioTrackEncoding: Int? = null,
    val audioTrackSampleRate: Int? = null, val audioTrackChannelConfig: Int? = null, val observedRoute: String? = null, val decoderName: String? = null, val sourceValidBits: Int? = null, val lastSourceDecision: SourceDecision? = null,
    val audioTrackGeneration: Long = 0, val sourcePcmLayout: dev.usbdac.media3.PcmLayoutDescriptor? = null, val producerPcmLayout: dev.usbdac.media3.PcmLayoutDescriptor? = null,
    val wirePcmLayout: dev.usbdac.media3.PcmLayoutDescriptor? = null, val wireToInput: List<Int>? = null,
    val nativePcmLayout: dev.usbdac.media3.PcmLayoutDescriptor? = null, val nativeLayoutOccurrence: String? = null,
    /** In-process lease identity for the layout fields; not a receipt or open authority. */
    val layoutOutputIdentity: dev.usbdac.PcmOutput? = null,
    val digitalPcmInputEncoding: Int? = null, val digitalPcmOutputEncoding: Int? = null,
    val digitalPcmConversion: String? = null,
    val dsdEvidence: DsdPlaybackEvidence? = null,
    val dsdConvertedPcm: dev.usbdac.media3.DsdConvertedPcmSnapshot? = null,
    val platformDrm: PlatformDrmPlaybackReport? = null,
    val platformRestartFailure: PlatformRestartFailure? = null)
