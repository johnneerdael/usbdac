package dev.usbdac.formats.vgmstream

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import dev.usbdac.formats.essential.NativeAudioBackendRegistration

/** A recipe, not another router or Player binding. */
@OptIn(UnstableApi::class)
public object VgmstreamRegistration {
    public fun create(selections:Map<String,VgmstreamSelection> = emptyMap()):NativeAudioBackendRegistration = VgmstreamBackend(selections)
}
