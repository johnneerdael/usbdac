package dev.usbdac.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener

/** Records actual stock DataSource open attempts and close outcomes without changing reads. */
@OptIn(UnstableApi::class)
internal class RetirementDataSourceFactory(private val delegate: DataSource.Factory,
    private val registry: PlaybackRetirementRegistry, private val tracker: StockSourceRetirement,
    private val attemptSupplier: () -> StockAttemptRetirement? = { null }, private val knownLazyAttempt: Boolean = false) : DataSource.Factory {
    override fun createDataSource(): DataSource {
        val ticket = registry.register("STOCK_DATA_SOURCE")
        val attempt = attemptSupplier()
        val attemptTicket = attempt?.register(StockAttemptRetirement.Kind.SOURCE, knownLazyAttempt, if (knownLazyAttempt) ({ ticket.notApplicable() }) else null)
        val scope = tracker.current()
        if (scope == null && attempt == null) tracker.unknown("stock DataSource lacks period association")
        val source = try { delegate.createDataSource() } catch (error: Throwable) {
            scope?.sourceFailure("DataSource factory failed: ${error.javaClass.simpleName}")
            attempt?.unresolved(attemptTicket)
            ticket.failed("DataSource factory failed: ${error.javaClass.simpleName}"); throw error
        }
        return TrackedDataSource(source, registry, ticket, scope, scope?.defaultLazySource == true, attempt, attemptTicket, knownLazyAttempt)
    }
}

@OptIn(UnstableApi::class)
private class TrackedDataSource(private val delegate: DataSource, private val registry: PlaybackRetirementRegistry,
    initial: PlaybackRetirementTicket, private val scope: StockSourceRetirement.Scope?, private val defaultLazy: Boolean,
    private val attempt: StockAttemptRetirement?, private var attemptTicket: StockAttemptRetirement.Ticket?, private val knownLazyAttempt: Boolean) : DataSource {
    private var everOpened = false
    private var attemptOpen = false
    private var current: PlaybackRetirementTicket? = initial
    init { scope?.sourceCreated { if (!everOpened && defaultLazy) current?.notApplicable() } }
    override fun addTransferListener(transferListener: TransferListener) = delegate.addTransferListener(transferListener)
    override fun open(dataSpec: DataSpec): Long {
        if (attempt != null && attemptTicket == null) attemptTicket = attempt.register(StockAttemptRetirement.Kind.SOURCE, knownLazyAttempt)
        if (attempt != null) attempt.opened(attemptTicket)
        val ticket = current ?: registry.register("STOCK_DATA_SOURCE").also { current = it }
        everOpened = true; attemptOpen = true; scope?.sourceOpened()
        attempt?.observeFlacOpening(this)
        return try { delegate.open(dataSpec).also { length ->
            try { attempt?.observeFlacOpen(this, dataSpec.uri, delegate.uri, dataSpec.position, dataSpec.length, length, delegate.responseHeaders) }
            catch (_: Exception) { attempt?.observeFlacOpenFailed() /* Optional proof must not change playback. */ }
        } } catch (error: Throwable) {
            attempt?.observeFlacOpenFailed()
            // Open can have acquired resources before failing. Only a later real close settles it.
            ticket.unknown("DataSource open failed; close outcome pending")
            throw error
        }
    }
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val count = delegate.read(buffer, offset, length)
        if (count > 0) attempt?.observeFlacRead(this, buffer, offset, count)
        else if (count == androidx.media3.common.C.RESULT_END_OF_INPUT) attempt?.observeFlacEof(this)
        return count
    }
    override fun getUri(): Uri? = delegate.uri
    override fun getResponseHeaders(): Map<String, List<String>> = delegate.responseHeaders
    override fun close() {
        val ticket = current
        ticket?.releaseRequested()
        try { delegate.close(); attempt?.observeFlacClose(this); ticket?.quiescent(); current = null; scope?.sourceClosed(attemptOpen); attemptOpen = false; attemptTicket?.let { attempt?.completed(it) }; attemptTicket = null }
        catch (error: Throwable) { scope?.sourceFailure("DataSource close failed: ${error.javaClass.simpleName}"); ticket?.failed("DataSource close failed: ${error.javaClass.simpleName}"); attempt?.unresolved(attemptTicket); throw error }
    }
}
