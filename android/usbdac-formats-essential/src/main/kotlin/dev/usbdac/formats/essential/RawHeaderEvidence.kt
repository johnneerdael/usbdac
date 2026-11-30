package dev.usbdac.formats.essential

/** Revalidates the original sniff and all inspected bytes before any raw fallback. */
internal object RawHeaderEvidence {
    fun verify(cursor: ContainerHeaderCursor, prefix: ByteArray, deadline: Long,
        validateOwner: () -> Unit, invalidateOwner: () -> Unit) {
        try {
            validateOwner()
            if (!cursor.read(0, prefix.size).contentEquals(prefix)) throw SourceChangedException("Sniff prefix changed")
            cursor.verifyRawEvidence(deadline, admission = true)
            validateOwner()
        } catch (changed: SourceChangedException) { invalidateOwner(); throw changed }
    }
}
