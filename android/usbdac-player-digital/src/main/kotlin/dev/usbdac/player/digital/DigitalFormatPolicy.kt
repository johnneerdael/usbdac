package dev.usbdac.player.digital

import android.media.AudioFormat
import android.os.Build
import androidx.media3.common.MimeTypes

/** Exact coded transport identity; base layers never authorize an enhanced stream. */
internal fun digitalEncoding(mime: String?): Int? = when (mime) {
    MimeTypes.AUDIO_AC3 -> AudioFormat.ENCODING_AC3
    MimeTypes.AUDIO_E_AC3 -> AudioFormat.ENCODING_E_AC3
    MimeTypes.AUDIO_E_AC3_JOC -> if (Build.VERSION.SDK_INT >= 28) AudioFormat.ENCODING_E_AC3_JOC else null
    MimeTypes.AUDIO_TRUEHD -> AudioFormat.ENCODING_DOLBY_TRUEHD
    else -> null
}

fun isDigitalCodedCandidate(mime: String?): Boolean = mime in setOf(
    MimeTypes.AUDIO_AC3, MimeTypes.AUDIO_E_AC3, MimeTypes.AUDIO_E_AC3_JOC, MimeTypes.AUDIO_TRUEHD)
