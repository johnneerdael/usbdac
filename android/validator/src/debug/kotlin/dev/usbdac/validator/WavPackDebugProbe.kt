package dev.usbdac.validator

import dev.usbdac.formats.archive.ArchiveFormats
import dev.usbdac.formats.archive.WavPackCompanionResolver
import dev.usbdac.formats.archive.WavPackFaultProbe
import dev.usbdac.media3.NativePcmObservationChannel

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal object WavPackDebugProbe {
    fun create(channel: NativePcmObservationChannel, resolver: WavPackCompanionResolver, associationId: String,
        correctionHash: ByteArray, offset: Long): ArchiveFormats =
        WavPackFaultProbe.create(channel, resolver, associationId, correctionHash, offset)
}
