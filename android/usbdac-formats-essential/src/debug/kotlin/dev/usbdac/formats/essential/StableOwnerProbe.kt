package dev.usbdac.formats.essential

import android.net.Uri
import android.content.Context
import android.system.Os
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.io.File
import java.io.IOException

/** Debug-only, bounded local owner checks for the configured-player acceptance route. */
@OptIn(UnstableApi::class)
object StableOwnerProbe {
    fun run(context: Context, directory: File): String {
        val scratch = java.nio.file.Files.createTempDirectory(directory.toPath(), "stable-owner-").toFile()
        val regular = File(scratch, "input.bin")
        val fifo = File(scratch, "input.fifo")
        val cleanup = mutableListOf<() -> Unit>()
        val events = mutableListOf<String>()
        fun listener() = object : TransferListener {
            override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) { events += "initializing" }
            override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) { events += "start" }
            override fun onBytesTransferred(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean, bytesTransferred: Int) { events += "bytes:$bytesTransferred" }
            override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) { events += "end" }
        }
        try {
            regular.writeBytes(ByteArray(16) { it.toByte() })
            val owner = StableLocalDataSource(); cleanup += { owner.close() }; owner.addTransferListener(listener())
            check(owner.open(DataSpec.Builder().setUri(Uri.fromFile(regular)).setPosition(2).setLength(8).build()) == 8L)
            val byte = ByteArray(1)
            check(owner.readAt(5, byte, 0, 1) == 1 && byte[0] == 7.toByte())
            check(owner.read(byte, 0, 1) == 1 && byte[0] == 2.toByte())
            owner.seekTo(7); check(owner.read(byte, 0, 1) == 1 && byte[0] == 9.toByte())
            owner.close(); owner.close()
            check(events == listOf("initializing", "start", "bytes:1", "bytes:1", "bytes:1", "end"))
            events.clear()
            val overlong = StableLocalDataSource(); cleanup += { overlong.close() }; overlong.addTransferListener(listener())
            try { overlong.open(DataSpec.Builder().setUri(Uri.fromFile(regular)).setPosition(8).setLength(20).build()); error("overlong grant accepted") }
            catch (_: LocalCandidateRefusedException) { }
            overlong.close(); check(events.isEmpty())
            // The origin is created reflectively only in this debug probe; production
            // origins remain builder-issued and tied to the exact factory instance.
            val genericFactory = androidx.media3.datasource.DefaultDataSource.Factory(context)
            val originConstructor = dev.usbdac.player.DefaultDataSourceOrigin::class.java.getDeclaredConstructor(DataSource.Factory::class.java)
            val origin = originConstructor.newInstance(genericFactory)
            val fallback = HostInputSession(genericFactory, DataSpec.Builder().setUri(Uri.fromFile(regular)).setPosition(8).setLength(20).build(), true, origin)
            cleanup += { fallback.close() }
            fallback.addTransferListener(listener()); fallback.open(); fallback.close()
            check(events == listOf("initializing", "start", "end")); events.clear()
            Os.mkfifo(fifo.absolutePath, 384)
            val refused = StableLocalDataSource(); cleanup += { refused.close() }; refused.addTransferListener(listener())
            try { refused.open(DataSpec.Builder().setUri(Uri.fromFile(fifo)).build()); error("FIFO accepted") }
            catch (_: LocalCandidateRefusedException) { }
            refused.close(); check(events.isEmpty())
            val failedRetirement = dev.usbdac.sourceio.StableSourceDebug.withRetirementFailure()
            cleanup += { failedRetirement.close() }
            try { failedRetirement.open(DataSpec.Builder().setUri(Uri.fromFile(fifo)).build()); error("close failure ignored") }
            catch (_: LocalCandidateRetirementException) { }
            var genericOpened = false
            val mustNotOpen = DataSource.Factory { genericOpened = true; error("fallback opened after uncertain retirement") }
            val failOrigin = originConstructor.newInstance(mustNotOpen)
            val failedSession = HostInputSession(mustNotOpen, DataSpec.Builder().setUri(Uri.fromFile(fifo)).build(), true, failOrigin) {
                dev.usbdac.sourceio.StableSourceDebug.withRetirementFailure()
            }
            cleanup += { failedSession.close() }
            try { failedSession.open(); error("uncertain retirement ignored") } catch (_: LocalCandidateRetirementException) { }
            check(!genericOpened)
            val mutation = StableLocalDataSource(); cleanup += { mutation.close() }
            mutation.open(DataSpec.Builder().setUri(Uri.fromFile(regular)).build())
            regular.appendBytes(byteArrayOf(16))
            try { mutation.validateIdentity(); error("mutation ignored") } catch (_: SourceChangedException) { }
            try { mutation.readAt(0, byte, 0, 1); error("mutation not latched") } catch (_: SourceChangedException) { }
            mutation.close()
            return "pass listener_order=1 fallback_events=1 fifo_nonblocking=1 overlong_refused=1 close_failure_terminal=1 subrange=1 mutation_latched=1"
        } finally {
            cleanup.asReversed().forEach { runCatching(it) }
            regular.delete(); fifo.delete(); scratch.delete()
        }
    }
}
