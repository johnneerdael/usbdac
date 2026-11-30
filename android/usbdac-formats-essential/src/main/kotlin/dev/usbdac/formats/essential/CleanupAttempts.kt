package dev.usbdac.formats.essential

/** Runs every owned cleanup step while retaining the first failure and its successors. */
internal class CleanupAttempts(private val onFailure: (Throwable) -> Unit) {
    private var failure: Throwable? = null
    fun run(action: () -> Unit) {
        try { action() } catch (error: Throwable) {
            if (failure == null) failure = error else if (failure !== error) failure!!.addSuppressed(error)
            try { onFailure(error) } catch (reporting: Throwable) { if (reporting !== error) error.addSuppressed(reporting) }
        }
    }
    fun throwIfFailed() { failure?.let { throw it } }
}
