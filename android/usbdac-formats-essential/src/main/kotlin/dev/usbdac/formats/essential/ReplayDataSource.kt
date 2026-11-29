package dev.usbdac.formats.essential

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.io.IOException

internal fun stockRepositionFailure(position: Long, relative: Long, length: Long, failure: IOException): IOException =
    IOException("Stock DataSpec reposition refused: position=$position relative=$relative length=$length", failure)

/** Leases the preflight connection once at a time; closing a lease does not close the owner. */
@OptIn(UnstableApi::class)
internal class ReplayDataSourceFactory(private val original: DataSpec, private val input: ReplayHostIo,
    private val onLeaseClosed: () -> Unit, private val host: HostInputSession, private val beforeReposition: ((Long, Long, Long) -> Unit)? = null,
    private val beforeRead: (() -> Unit)? = null) : DataSource.Factory {
    private var leased = false
    private var revoked = false
    private val initialEtag = ProgressiveRequestPolicy.strongEtag(host.responseHeaders())
    override fun createDataSource(): DataSource = object : DataSource {
        private var open = false
        private var remaining = C.LENGTH_UNSET.toLong()
        override fun addTransferListener(transferListener: TransferListener) = host.addTransferListener(transferListener)
        override fun open(dataSpec: DataSpec): Long {
            synchronized(this@ReplayDataSourceFactory) {
                if (revoked) throw IOException("Host input lease is retired")
                if (leased) throw IOException("Host input already leased")
                if (dataSpec.uri != original.uri || dataSpec.key != original.key || dataSpec.position < original.position ||
                    dataSpec.uriPositionOffset != original.uriPositionOffset || dataSpec.httpMethod != original.httpMethod ||
                    dataSpec.flags != original.flags || (dataSpec.httpBody == null) != (original.httpBody == null) ||
                    (dataSpec.httpBody != null && !dataSpec.httpBody!!.contentEquals(original.httpBody!!)))
                    throw IOException("Changed source identity or range")
                ProgressiveRequestPolicy.validateHeaders(original.httpRequestHeaders, dataSpec.httpRequestHeaders, initialEtag)
                val relative = dataSpec.position - original.position
                val ifRange = dataSpec.httpRequestHeaders.entries.firstOrNull { it.key.equals("If-Range", ignoreCase = true) }?.value
                if (relative != input.position()) {
                    beforeReposition?.invoke(dataSpec.position, relative, dataSpec.length)
                    input.seekForStock(relative) { host.reopen(relative, dataSpec, ifRange) }
                }
                val available = if (input.size() == C.LENGTH_UNSET.toLong()) C.LENGTH_UNSET.toLong() else input.size() - relative
                if (available < C.LENGTH_UNSET.toLong()) throw IOException("Range outside source")
                if (dataSpec.length != C.LENGTH_UNSET.toLong() && available != C.LENGTH_UNSET.toLong() && dataSpec.length > available)
                    throw IOException("Range outside source")
                leased = true; open = true
                remaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) dataSpec.length else available
                return remaining
            }
        }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            check(open) { "DataSource is closed" }
            if (length == 0) return 0
            if (remaining == 0L) return C.RESULT_END_OF_INPUT
            beforeRead?.invoke()
            val allowed = if (remaining == C.LENGTH_UNSET.toLong()) length else minOf(length.toLong(), remaining).toInt()
            val n = input.read(buffer, offset, allowed)
            if (n > 0 && remaining != C.LENGTH_UNSET.toLong()) remaining -= n
            return n
        }
        override fun getUri(): Uri? = if (open) host.resolvedUri() else null
        override fun getResponseHeaders(): Map<String, List<String>> = if (open) host.responseHeaders() else emptyMap()
        override fun close() {
            synchronized(this@ReplayDataSourceFactory) {
                if (!open) return
                open = false; leased = false
            }
            onLeaseClosed()
        }
    }
    @Synchronized fun hasLease(): Boolean = leased
    @Synchronized fun revoke() { revoked = true }
}
