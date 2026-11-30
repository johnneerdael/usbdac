package dev.usbdac.formats.essential

/** Internal per-binding hook; only the debug source set supplies an implementation. */
internal interface SourceCloseDiagnostics {
    fun sourceClose(occurrence: dev.usbdac.media3.NativePcmOccurrence, state: String, detail: String)
}
