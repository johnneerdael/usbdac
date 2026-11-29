package dev.usbdac.sourceio

import android.system.Os
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import java.io.IOException

/** Debug-only fault injection; no production factory exposes descriptor ownership. */
@OptIn(UnstableApi::class)
object StableSourceDebug {
    fun withRetirementFailure(): StableLocalDataSource = StableLocalDataSource { fd ->
        Os.close(fd)
        throw IOException("injected close failure")
    }
}
