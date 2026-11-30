package dev.usbdac.formats.essential

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/** A single loader-owned DataSource lease with positions relative to the host's original DataSpec. */
@OptIn(UnstableApi::class)
internal class HostInputSession(private val factory: DataSource.Factory, private val original: DataSpec,
    private var seekable: Boolean, private val defaultOrigin: dev.usbdac.player.DefaultDataSourceOrigin? = null,
    private val localOwnerFactory: () -> StableLocalDataSource = { StableLocalDataSource() }) : Closeable, NativeHostIo {
    private val listeners = mutableListOf<androidx.media3.datasource.TransferListener>()
    fun addTransferListener(listener: androidx.media3.datasource.TransferListener) {
        if (listeners.any { it === listener }) return
        check(source == null) { "Transfer listener was not registered before opening" }
        listeners.add(listener)
    }
    fun resolvedUri(): android.net.Uri? = source?.uri
    fun responseHeaders(): Map<String, List<String>> = source?.responseHeaders ?: emptyMap()
    fun stableLocalOwner(): StableLocalDataSource? = source as? StableLocalDataSource
    @Volatile private var source: DataSource? = null
    private var unresolvedSource: DataSource? = null
    private var unresolvedFailure: Throwable? = null
    private var position = 0L
    private var length = original.length
    private val cancelled = AtomicBoolean(false)
    private var closed = false

    fun open() {
        check(!closed && source == null)
        checkCancelled()
        val uri = original.uri
        val eligible = defaultOrigin?.authorizes(factory) == true && uri.scheme == "file" && uri.authority.isNullOrEmpty() &&
            uri.query == null && uri.fragment == null && uri.path?.startsWith("/") == true && uri.path?.startsWith("/android_asset/") == false
        val candidate = if (eligible) localOwnerFactory() else factory.createDataSource()
        listeners.forEach(candidate::addTransferListener)
        try {
            val resolved = candidate.open(original)
            checkCancelled()
            if (length == C.LENGTH_UNSET.toLong() && resolved >= 0) length = resolved
            source = candidate
        } catch (e: Throwable) {
            if (e is LocalCandidateRetirementException) { unresolvedSource = candidate; unresolvedFailure = e; throw e }
            try { candidate.close() } catch (closeError: Throwable) { e.addSuppressed(closeError); throw e }
            if (candidate !is StableLocalDataSource || e !is LocalCandidateRefusedException) throw e
            checkCancelled()
            val fallback = factory.createDataSource()
            listeners.forEach(fallback::addTransferListener)
            try {
                val resolved = fallback.open(original)
                checkCancelled()
                if (length == C.LENGTH_UNSET.toLong() && resolved >= 0) length = resolved
                source = fallback
            } catch (failure: Throwable) {
                failure.addSuppressed(e)
                try { fallback.close() } catch (closeError: Throwable) { failure.addSuppressed(closeError) }
                throw failure
            }
        }
    }
    override fun size(): Long = length
    override fun isSeekable(): Boolean = seekable
    /** Stock child retains its ordinary attempt-and-propagate range semantics after commit. */
    fun allowStockReopen() { seekable = true }
    override fun isCancelled(): Boolean = cancelled.get()
    override fun position(): Long = position
    override fun read(bytes: ByteArray, offset: Int, count: Int): Int {
        checkCancelled()
        if (offset < 0 || count < 0 || offset > bytes.size - count) throw IndexOutOfBoundsException()
        if (count == 0) return 0
        if (length != C.LENGTH_UNSET.toLong() && position >= length) return C.RESULT_END_OF_INPUT
        val available = if (length == C.LENGTH_UNSET.toLong()) count else minOf(count.toLong(), length - position).toInt()
        val n = checkNotNull(source) { "Input is not open" }.read(bytes, offset, available)
        checkCancelled()
        if (n == 0) throw IOException("DataSource returned zero for non-empty read")
        if (n > available || n < C.RESULT_END_OF_INPUT) throw IOException("Invalid DataSource read result: $n")
        if (n > 0) position = Math.addExact(position, n.toLong())
        return n
    }
    /** Reopen only under a host-provided seekability contract and never overlap two leases. */
    override fun seek(relative: Long) {
        checkCancelled()
        if (!seekable) throw IOException("Input is not seekable")
        if (relative < 0 || (length != C.LENGTH_UNSET.toLong() && relative > length)) throw IOException("Seek outside granted range")
        if (relative == position && (source != null || (length >= 0 && relative == length))) return
        (source as? StableLocalDataSource)?.let { it.seekTo(relative); position = relative; return }
        val absolute = try { Math.addExact(original.position, relative) } catch (e: ArithmeticException) { throw IOException("Position overflow", e) }
        val remaining = if (length == C.LENGTH_UNSET.toLong()) C.LENGTH_UNSET.toLong() else length - relative
        val request = original.buildUpon().setPosition(absolute).setLength(remaining).build()
        reopen(relative, request, null)
    }
    /** Stock reopens preserve the exact validated DataSpec, including flags and If-Range. */
    fun reopen(relative: Long, request: DataSpec, expectedEtag: String?) {
        checkCancelled()
        if (!seekable) throw IOException("Input is not seekable")
        if (relative < 0 || (length != C.LENGTH_UNSET.toLong() && relative > length)) throw IOException("Seek outside granted range")
        (source as? StableLocalDataSource)?.let { it.seekTo(relative); position = relative; return }
        val previous = source
        source = null
        previous?.close()
        if (length != C.LENGTH_UNSET.toLong() && relative == length) { position = relative; return }
        val next = factory.createDataSource()
        listeners.forEach(next::addTransferListener)
        try {
            val opened = next.open(request)
            if (expectedEtag != null && ProgressiveRequestPolicy.strongEtag(next.responseHeaders) != expectedEtag)
                throw IOException("Reopened resource does not match If-Range")
            val maxAvailable = if (length == C.LENGTH_UNSET.toLong()) C.LENGTH_UNSET.toLong() else length - relative
            if (maxAvailable != C.LENGTH_UNSET.toLong() && opened != C.LENGTH_UNSET.toLong() && opened < maxAvailable &&
                (request.length == C.LENGTH_UNSET.toLong() || request.length >= maxAvailable))
                throw IOException("Reopened range shorter than granted remainder")
            source = next; position = relative
        } catch (e: Throwable) {
            try { next.close() } catch (closeError: Throwable) { e.addSuppressed(closeError) }
            throw e
        }
    }
    /** Cooperative only: a blocked host read is not forcibly closed on another thread. */
    fun cancel() { cancelled.set(true); (source as? StableLocalDataSource)?.cancel() }
    private fun checkCancelled() { if (cancelled.get()) throw IOException("Input cancelled") }
    override fun close() {
        unresolvedFailure?.let { throw IOException("Source retirement remains unresolved", it) }
        if (closed) return; closed = true; val previous = source; source = null
        try { previous?.close() } catch (failure: Throwable) { unresolvedSource = previous; unresolvedFailure = failure; throw failure }
    }
}
