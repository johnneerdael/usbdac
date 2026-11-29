package dev.usbdac.formats.essential

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import dev.usbdac.media3.NativePcmOccurrence

/** Per-player debug evidence; no PCM observation and no process-wide registry. */
@OptIn(UnstableApi::class)
class DebugSourceCloseProbe {
    data class Snapshot(val registered: Int, val closed: Int, val failed: Int, val noSession: Int, val pending: Int)
    private val lock = Any()
    private val occurrences = linkedMapOf<NativePcmOccurrence, String?>()
    internal val lifetime: NativePeriodLifetime = object : NativePeriodLifetime, SourceCloseDiagnostics {
        override fun acquire() = true
        override fun retired() = Unit
        override fun registerPreparation(owner: NativePcmOccurrence): NativePreparationClaim? {
            synchronized(lock) { check(!occurrences.containsKey(owner)); occurrences[owner] = null }
            return null
        }
        override fun sourceClose(occurrence: NativePcmOccurrence, state: String, detail: String) {
            synchronized(lock) {
                if (!occurrences.containsKey(occurrence) || occurrences[occurrence] != null) return
                occurrences[occurrence] = when {
                    state == "source_retirement_failed" -> "failed"
                    state == "source_retired" && detail == "host input closed" -> "closed"
                    state == "source_retired" && detail == "no host session created" -> "no_session"
                    else -> "failed"
                }
            }
        }
    }
    val component = EssentialFormats(periodLifetime = lifetime)
    fun snapshot(): Snapshot = synchronized(lock) {
        val values = occurrences.values
        Snapshot(values.size, values.count { it == "closed" }, values.count { it == "failed" },
            values.count { it == "no_session" }, values.count { it == null })
    }
}
