package dev.usbdac.sourceio

import android.net.Uri
import android.system.Os
import android.system.OsConstants
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import java.io.FileDescriptor
import java.io.IOException

/** One open local resource, with independent sequential and positional cursors. */
@OptIn(UnstableApi::class)
@UnstableApi
class StableLocalDataSource internal constructor(private val closeFd: (FileDescriptor) -> Unit) : BaseDataSource(false), OwnedLocalInputLease {
    constructor() : this({ Os.close(it) })
    private data class Identity(val dev: Long, val inode: Long, val size: Long,
        val mtimeSeconds: Long, val mtimeNanos: Long?, val ctimeSeconds: Long, val ctimeNanos: Long?)
    private var descriptor: FileDescriptor? = null
    private var unresolvedDescriptor: FileDescriptor? = null
    private var retirementFailure: Throwable? = null
    private var identity: Identity? = null
    private var currentUri: Uri? = null
    private var base = 0L
    private var length = 0L
    private var cursor = 0L
    private var resourceToken: String? = null
    private var started = false
    private val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
    private val changed = java.util.concurrent.atomic.AtomicBoolean(false)

    @Synchronized
    override fun open(dataSpec: DataSpec): Long {
        check(descriptor == null && !started)
        val uri = dataSpec.uri
        require(uri.scheme == "file" && uri.query == null && uri.fragment == null &&
            uri.path != null && uri.path!!.startsWith("/") && !uri.path!!.startsWith("/android_asset/"))
        var opened: FileDescriptor? = null
        var initialized = false
        try {
            opened = Os.open(uri.path!!, OsConstants.O_RDONLY or OsConstants.O_CLOEXEC or OsConstants.O_NONBLOCK, 0)
            val st = Os.fstat(opened)
            if (!OsConstants.S_ISREG(st.st_mode) || st.st_size < 0 || dataSpec.position > st.st_size)
                throw IOException("Local source is not a bounded regular file or range is invalid")
            val available = st.st_size - dataSpec.position
            if (dataSpec.length != C.LENGTH_UNSET.toLong() && dataSpec.length > available)
                throw IOException("Local range exceeds file; use normal source semantics")
            val granted = if (dataSpec.length == C.LENGTH_UNSET.toLong()) available else dataSpec.length
            if (granted < 0) throw IOException("Invalid local source length")
            initialized = true; transferInitializing(dataSpec)
            descriptor = opened; opened = null
            identity = statIdentity(st); base = dataSpec.position; length = granted; cursor = 0; currentUri = uri
            resourceToken = java.util.UUID.randomUUID().toString()
            transferStarted(dataSpec); started = true
            return granted
        } catch (t: Throwable) {
            var closeFailure: Throwable? = null
            opened?.let { try { closeFd(it) } catch (close: Throwable) { unresolvedDescriptor = it; closeFailure = close } }
            descriptor?.let { try { closeFd(it) } catch (close: Throwable) { unresolvedDescriptor = it; closeFailure = close } }
            descriptor = null; identity = null; currentUri = null; resourceToken = null
            if (closeFailure != null) {
                retirementFailure = closeFailure
                throw LocalCandidateRetirementException("Candidate descriptor retirement failed", closeFailure!!).also { it.addSuppressed(t) }
            }
            if (!initialized && t !is Error) throw LocalCandidateRefusedException("Local positional capability unavailable", t)
            if (t is IOException) throw t
            if (t is Error) throw t
            throw IOException("Unable to open local source", t)
        }
    }

    @Synchronized
    override fun read(buffer: ByteArray, offset: Int, readLength: Int): Int {
        if (readLength == 0) return 0
        val n = readAt(cursor, buffer, offset, readLength)
        if (n > 0) cursor = Math.addExact(cursor, n.toLong())
        return n
    }

    @Synchronized
    override fun readAt(relative: Long, buffer: ByteArray, offset: Int, count: Int): Int {
        if (cancelled.get()) throw IOException("Input cancelled")
        if (changed.get()) throw SourceChangedException("Local source previously changed")
        if (relative < 0 || offset < 0 || count < 0 || offset > buffer.size - count) throw IOException("Invalid positional read")
        val fd = descriptor ?: throw IOException("Local source closed")
        if (count == 0) return 0
        if (relative >= length) return C.RESULT_END_OF_INPUT
        val allowed = minOf(count.toLong(), length - relative).toInt()
        val absolute = try { Math.addExact(base, relative) } catch (e: ArithmeticException) { throw IOException("Local range overflow", e) }
        val n = try { Os.pread(fd, buffer, offset, allowed, absolute) } catch (e: Exception) { throw IOException("Local positional read failed", e) }
        if (cancelled.get()) throw IOException("Input cancelled")
        if (n <= 0) throw IOException("Local source truncated during read")
        bytesTransferred(n)
        return n
    }

    @Synchronized
    override fun validateIdentity() {
        val fd = descriptor ?: throw IOException("Local source closed")
        val current = try { statIdentity(Os.fstat(fd)) } catch (e: Exception) { throw IOException("Cannot validate local source", e) }
        if (changed.get() || current != identity) { changed.set(true); throw SourceChangedException("Local source identity or metadata changed") }
    }

    @Synchronized
    fun stabilityReceipt(): String {
        val value = identity ?: throw IOException("Local source closed")
        return if (value.mtimeNanos == null) "stable_handle_mutation_checked_seconds"
        else "stable_handle_mutation_checked_nanoseconds"
    }

    @Synchronized
    override fun resourceReceipt(): LocalResourceReceipt = LocalResourceReceipt(
        resourceToken ?: throw SourceChangedException("Local resource retired"), base, length, stabilityReceipt())

    @Synchronized
    fun seekTo(relative: Long) { if (cancelled.get()) throw IOException("Input cancelled"); if (relative < 0 || relative > length) throw IOException("Local seek outside granted range"); cursor = relative }
    override fun cancel() { cancelled.set(true) }
    override fun isCancelled(): Boolean = cancelled.get()
    @Synchronized override fun grantedLength(): Long { if (descriptor == null) throw IOException("Local source closed"); return length }
    fun invalidate() { changed.set(true) }
    @Synchronized
    override fun getUri(): Uri? = currentUri
    @Synchronized
    override fun close() {
        retirementFailure?.let { throw IOException("Local descriptor retirement remains unresolved", it) }
        val old = descriptor; descriptor = null; identity = null; currentUri = null; resourceToken = null
        try { if (old != null) closeFd(old) } catch (e: Exception) { unresolvedDescriptor = old; retirementFailure = e; throw IOException("Local close failed", e) }
        finally { if (started) { started = false; transferEnded() } }
    }

    private fun statIdentity(s: android.system.StructStat): Identity = if (android.os.Build.VERSION.SDK_INT >= 27)
        highResolutionIdentity(s) else Identity(s.st_dev, s.st_ino, s.st_size, s.st_mtime, null, s.st_ctime, null)

    @android.annotation.TargetApi(27)
    private fun highResolutionIdentity(s: android.system.StructStat) = Identity(s.st_dev, s.st_ino, s.st_size,
        s.st_mtim.tv_sec, s.st_mtim.tv_nsec, s.st_ctim.tv_sec, s.st_ctim.tv_nsec)
}

@UnstableApi data class LocalResourceReceipt(val token: String, val grantOffset: Long, val grantLength: Long, val stability: String)
class LocalCandidateRefusedException(message: String, cause: Throwable) : IOException(message, cause)
class LocalCandidateRetirementException(message: String, cause: Throwable) : IOException(message, cause)
class SourceChangedException(message: String) : IOException("SOURCE_CHANGED: $message")
