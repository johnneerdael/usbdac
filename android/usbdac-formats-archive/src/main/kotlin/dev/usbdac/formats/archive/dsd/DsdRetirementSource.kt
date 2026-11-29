package dev.usbdac.formats.archive.dsd

import dev.usbdac.formats.essential.NativeBackendRequest
import java.util.concurrent.atomic.AtomicBoolean

/** Reserve source-context ownership before an archive decoder/host can be acquired. */
internal fun trackedDsdSource(request: NativeBackendRequest, create: () -> DsdSource): DsdSource {
    val ticket = request.retirementRegistry?.register("ARCHIVE_DSD_SOURCE")
    val source = try { create() } catch (error: Throwable) {
        ticket?.unknown("archive DSD source construction disposition unknown: ${error.javaClass.simpleName}")
        throw error
    }
    return object : DsdSource by source {
        private val closed = AtomicBoolean(false)
        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            ticket?.releaseRequested()
            try { source.close(); ticket?.quiescent() }
            catch (error: Throwable) { ticket?.failed("archive DSD source close failed: ${error.javaClass.simpleName}"); throw error }
        }
    }
}
