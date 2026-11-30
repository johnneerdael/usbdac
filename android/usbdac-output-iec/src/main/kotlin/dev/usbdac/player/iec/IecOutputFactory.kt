package dev.usbdac.player.iec

import android.media.AudioAttributes
import android.os.Build
import dev.usbdac.player.IecAttributes

internal fun platformAttributes(value: AudioAttributes): IecAttributes = IecAttributes(value.usage,value.contentType,value.flags,
    if(Build.VERSION.SDK_INT>=29) value.allowedCapturePolicy else -1,
    if(Build.VERSION.SDK_INT>=32) value.spatializationBehavior else -1,
    if(Build.VERSION.SDK_INT>=32) value.isContentSpatialized else false,
    if(Build.VERSION.SDK_INT>=29) value.areHapticChannelsMuted() else false)
