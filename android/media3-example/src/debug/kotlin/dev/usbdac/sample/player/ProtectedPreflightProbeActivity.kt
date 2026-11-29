package dev.usbdac.sample.player

import android.app.Activity
import android.os.Bundle
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import dev.usbdac.StreamRequest
import dev.usbdac.formats.essential.EssentialFormats
import dev.usbdac.media3.OpenedOutput
import dev.usbdac.media3.OutputSource
import dev.usbdac.player.SourceDecisionStatus
import dev.usbdac.player.SourceProtectionException
import dev.usbdac.player.UsbDacPlayback
import dev.usbdac.player.UsbDacPlayer
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/** Debug-only synthetic encrypted-sample-entry signal; no encrypted content or key is supplied. */
class ProtectedPreflightProbeActivity : Activity() {
    private var playback: UsbDacPlayback? = null
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (intent.action != "dev.usbdac.media3.example.RUN_PROTECTED_PREFLIGHT_PROBE") { finish(); return }
        window.decorView.postDelayed({ if (!isFinishing) { Log.e("ProtectedPreflight", "deadline expired"); finish() } }, 15000)
        val bytes = assets.open("expanded/alac24.m4af").use { it.readBytes() }
        val at = findAudioSampleEntryType(bytes)
        check(bytes.copyOfRange(at, at + 4).contentEquals("alac".toByteArray()))
        "enca".toByteArray().copyInto(bytes, at)
        Log.i("ProtectedPreflight", "changed=stsd.sampleEntry.fourcc offset=$at")
        val file = File(cacheDir, "protected-preflight-no-hint").also { it.writeBytes(bytes) }
        val opens = AtomicInteger()
        val target = object : OutputSource {
            override fun open(request: StreamRequest): OpenedOutput { opens.incrementAndGet(); error("Protected source opened output") }
            override fun close(output: OpenedOutput) = Unit
            override fun takeLookAgain() = false
            override fun setVolumeMultiplier(multiplier: Float) = Unit
        }
        val handle = UsbDacPlayer.Builder(this).setPlaybackExtension(EssentialFormats()).setPcmOutputSource(target).build()
        playback = handle
        handle.player.addListener(object : Player.Listener {
            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                var cause: Throwable? = error
                var protected = false
                while (cause != null) { if (cause is SourceProtectionException) protected = true; cause = cause.cause }
                val report = handle.signalPath.value
                val result = protected && opens.get() == 0 && report.decoderName == null && report.lastSourceDecision?.status == SourceDecisionStatus.PROTECTED
                Log.i("ProtectedPreflight", "result=$result protected=$protected outputOpens=${opens.get()} decoder=${report.decoderName} decision=${report.lastSourceDecision}")
                finish()
            }
        })
        handle.player.setMediaItem(MediaItem.fromUri(android.net.Uri.fromFile(file)))
        handle.player.prepare(); handle.player.play()
    }
    private fun findAudioSampleEntryType(bytes: ByteArray): Int {
        fun child(start: Int, end: Int, wanted: String): Pair<Int, Int> {
            var at = start
            while (at < end) {
                check(end - at >= 8)
                val size = java.nio.ByteBuffer.wrap(bytes, at, 4).order(java.nio.ByteOrder.BIG_ENDIAN).int
                check(size >= 8 && size <= end - at)
                if (String(bytes, at + 4, 4, Charsets.US_ASCII) == wanted) return at to (at + size)
                at += size
            }
            error("Missing $wanted box")
        }
        var start = 0; var end = bytes.size
        for (name in listOf("moov", "trak", "mdia", "minf", "stbl", "stsd")) {
            val box = child(start, end, name); start = box.first + 8; end = box.second
        }
        check(end - start >= 16)
        val count = java.nio.ByteBuffer.wrap(bytes, start + 4, 4).order(java.nio.ByteOrder.BIG_ENDIAN).int
        check(count == 1)
        val entry = start + 8
        val entrySize = java.nio.ByteBuffer.wrap(bytes, entry, 4).order(java.nio.ByteOrder.BIG_ENDIAN).int
        check(entrySize >= 8 && entrySize <= end - entry)
        return entry + 4
    }
    override fun onDestroy() { playback?.release(); playback = null; super.onDestroy() }
}
