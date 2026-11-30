package dev.usbdac.formats.openmpt

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import dev.usbdac.formats.essential.NativeAudioBackendRegistration

/** A recipe for one backend in a caller-owned, single Player binding. */
@OptIn(UnstableApi::class)
public object OpenMptRegistration {
    public fun create(repeatCount:Int=0):NativeAudioBackendRegistration = OpenMptBackend(repeatCount)
}
