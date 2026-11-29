package dev.usbdac.formats.essential

import android.app.Activity
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Debug-only private backend probe; it does not establish configured-player acceptance. */
@OptIn(UnstableApi::class)
class NativeBackendProbeActivity : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (intent.action != "dev.usbdac.formats.essential.RUN_NATIVE_PROBE") { finish(); return }
        val deadline = SystemClock.elapsedRealtime() + 20000
        Thread {
            try {
                val file = File(cacheDir, "native-probe.flac")
                assets.open("flac32.flac").use { input -> file.outputStream().use { input.copyTo(it) } }
                val reference = assets.open("flac32-reference.pcm").use { it.readBytes() }
                val dataSpec = DataSpec.Builder().setUri(Uri.fromFile(file)).build()
                val input = HostInputSession(DefaultDataSource.Factory(this), dataSpec, true)
                val output = ByteArrayOutputStream()
                fun accept(result: ByteArray) {
                    val data = ByteBuffer.wrap(result).order(ByteOrder.LITTLE_ENDIAN)
                    val magic = ByteArray(4); data.get(magic)
                    check(magic.contentEquals("UFB1".toByteArray()))
                    val count = data.int
                    repeat(count) {
                        val pts = data.long; val frames = data.int; val length = data.int
                        check(frames > 0 && length == frames * 8 && length <= data.remaining())
                        val pcm = ByteArray(length); data.get(pcm); output.write(pcm)
                        Log.i("NativeBackendProbe", "framePts=$pts frames=$frames bytes=$length")
                    }
                    check(!data.hasRemaining())
                }
                input.use {
                    input.open()
                    NativeInput.open(input, NativeCandidate(NativeContainer.FLAC, NativeCodec.FLAC)).use { demux ->
                        NativeDecoder.create(demux.descriptor()).use { decoder ->
                            while (true) {
                                check(SystemClock.elapsedRealtime() < deadline) { "deadline expired" }
                                val packet = demux.nextPacket() ?: break
                                val block = decoder.decode(packet)
                                accept(block)
                                check(output.size() <= reference.size) { "PCM exceeds reference" }
                            }
                            accept(decoder.decode(null))
                        }
                    }
                }
                val decoded = output.toByteArray()
                val ok = decoded.contentEquals(reference)
                Log.i("NativeBackendProbe", "result=$ok exact=${decoded.size} expected=${reference.size}")
            } catch (e: Throwable) { Log.e("NativeBackendProbe", "failed", e) }
            runOnUiThread { finish() }
        }.start()
    }
}
