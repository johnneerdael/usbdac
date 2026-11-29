package dev.usbdac

import android.hardware.usb.UsbDevice
import android.content.Intent
import android.os.SystemClock
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.common.util.UnstableApi
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.usbdac.formats.essential.EssentialFormats
import dev.usbdac.internal.*
import dev.usbdac.player.DebugSelectorBridge
import dev.usbdac.player.UsbDacPlayer
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import android.os.Binder
import android.os.Parcel
import android.hardware.usb.UsbConfiguration
import dev.usbdac.media3.*
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Software-only production Builder/selector/sink path; link implements no native DAC session. */
@UnstableApi
@RunWith(AndroidJUnit4::class)
class SelectedUsbPcmGoalTest {
    @Test fun configuredNamedWaveAndLegacyPcm() {
        listOf(1 to 4, 2 to 3, 6 to 0x3f, 6 to 0x60f, 8 to 0x63f).forEach { (channels, mask) ->
            val input = wave(channels, mask)
            val platform = GoalPlatform(channels)
            val done = CountDownLatch(1)
            var failure: Throwable? = null
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            var playback: dev.usbdac.player.UsbDacPlayback? = null
            var activity: SelectedUsbFocusActivity? = null
            try {
                activity = instrumentation.startActivitySync(Intent(instrumentation.context, SelectedUsbFocusActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as SelectedUsbFocusActivity
                val deadline = SystemClock.elapsedRealtime() + 10_000
                while (activity?.let { it.resumed && it.focused } != true && SystemClock.elapsedRealtime() < deadline) Thread.sleep(25)
                assertTrue("foreground activity did not gain focus (resumed=${activity?.resumed}, focused=${activity?.focused})",
                    activity?.let { it.resumed && it.focused } == true)
                instrumentation.runOnMainSync {
                    val context = checkNotNull(activity)
                    val factory = DataSource.Factory { ByteArrayDataSource(ByteArrayDataSource.UriResolver { input }) }
                    val builder = UsbDacPlayer.Builder(context).setSdkOutputPolicy(OutputPolicy(force = OutputKind.DIRECT_USB,
                        dacConfig = DacConfig(requireHardwareVolume = false))).setPlaybackExtension(EssentialFormats()).setDataSourceFactory(factory)
                    val handle = DebugSelectorBridge.install(builder) { _, policy -> OutputSelector(platform, policy) }.build()
                    playback = handle
                    handle.player.addListener(object : Player.Listener {
                        private fun trace(event: String) {
                            val player = handle.player
                            android.util.Log.i("SelectedUsbPcmGoal", "channels=$channels mask=$mask event=$event playWhenReady=${player.playWhenReady} suppression=${player.playbackSuppressionReason} state=${player.playbackState} error=${player.playerError}")
                        }
                        override fun onPlaybackStateChanged(state: Int) { trace("state:$state"); if (state == Player.STATE_ENDED) done.countDown() }
                        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) { trace("playWhenReady:$playWhenReady reason:$reason") }
                        override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) { trace("suppression:$playbackSuppressionReason") }
                        override fun onPlayerError(error: PlaybackException) { trace("failure:$error"); failure = error; done.countDown() }
                    })
                    handle.player.setMediaItem(MediaItem.fromUri("memory:///goal.wav"))
                    handle.player.prepare(); handle.player.play()
                    android.util.Log.i("SelectedUsbPcmGoal", "channels=$channels mask=$mask event=play-called playWhenReady=${handle.player.playWhenReady} suppression=${handle.player.playbackSuppressionReason} state=${handle.player.playbackState}")
                }
                assertTrue("playback timeout for $channels/$mask", done.await(30, TimeUnit.SECONDS))
                failure?.let { throw AssertionError("configured playback failed for $channels/$mask", it) }
            } finally {
                instrumentation.runOnMainSync {
                    try { playback?.release() } finally { activity?.finish() }
                }
            }
            val expected = ByteBuffer.allocate(128 * channels * 4).order(ByteOrder.LITTLE_ENDIAN).apply {
                repeat(128) { frame -> repeat(channels) { wire ->
                    val source = if (channels > 2 && wire < 2) 1 - wire else wire
                    putInt(frame * 1000 + source + 1)
                } }
            }.array()
            assertArrayEquals("wire PCM $channels/$mask", expected, platform.link.output.bytes.toByteArray())
            android.util.Log.i("SelectedUsbPcmGoal", "channels=$channels mask=$mask bytes=${platform.link.output.bytes.size()} permutation=${if (channels > 2) "swap-front" else "identity"} opens=${platform.link.opens} closes=${platform.link.closes} provenance=software")
            assertEquals(1, platform.link.opens)
            assertEquals(1, platform.link.closes)
        }
    }

    @Test fun selectedReceiptCannotBeReusedAndFailedRetirementBlocksPolicyReplacement() {
        assertTrue(SelectedPcmLayout::class.java.declaredConstructors.none { java.lang.reflect.Modifier.isPublic(it.modifiers) && !it.isSynthetic })
        val platform = GoalPlatform(6)
        val policy = OutputPolicy(force = OutputKind.DIRECT_USB, dacConfig = DacConfig(requireHardwareVolume = false))
        val request = StreamRequest.pcm(48000, 6, 32)
        val positions = listOf(CaptureChannelPosition.FRONT_LEFT, CaptureChannelPosition.FRONT_RIGHT,
            CaptureChannelPosition.FRONT_CENTER, CaptureChannelPosition.LOW_FREQUENCY,
            CaptureChannelPosition.BACK_LEFT, CaptureChannelPosition.BACK_RIGHT)
        val constraint = PcmChannelConstraint(positions)
        val selector = OutputSelector(platform, policy)
        val other = OutputSelector(GoalPlatform(6), policy)
        val (selected, receipt) = selector.openPcmLayout(request, constraint)
        val (another, anotherReceipt) = other.openPcmLayout(request, constraint)
        try {
            assertTrue(receipt.belongsTo(selected))
            assertFalse(receipt.belongsTo(another))
            assertFalse(anotherReceipt.belongsTo(selected))
            assertThrows(DacException::class.java) { selector.openPcmLayout(request, constraint) }
        } finally {
            selected.close(); another.close()
        }
        assertFalse(receipt.belongsTo(selected))
        val invalid = GoalPlatform(6)
        invalid.link.badMap = true
        assertThrows(IllegalStateException::class.java) { OutputSelector(invalid, policy).openPcmLayout(request, constraint) }
        assertEquals(0, invalid.link.opens)
        assertEquals(1, invalid.link.closes)
        val missing = GoalPlatform(6)
        missing.permitted = false
        assertEquals(DacErrorCode.PERMISSION_DENIED, assertThrows(DacException::class.java) {
            OutputSelector(missing, policy).openPcmLayout(request, constraint)
        }.code)

        val selectorFailure = GoalPlatform(6)
        selectorFailure.link.failClose = true
        val blockedSelector = OutputSelector(selectorFailure, policy)
        val (failedOutput, _) = blockedSelector.openPcmLayout(request, constraint)
        assertThrows(java.io.IOException::class.java) { failedOutput.close() }
        assertThrows(OutputRetirementException::class.java) { failedOutput.close() }
        assertThrows(DacException::class.java) { blockedSelector.openPcmLayout(request, constraint) }

        val failing = GoalPlatform(6)
        failing.link.failClose = true
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val builder = UsbDacPlayer.Builder(context).setSdkOutputPolicy(policy)
            val playback = DebugSelectorBridge.install(builder) { _, requested -> OutputSelector(failing, requested) }.build()
            try {
                val controller = checkNotNull(playback.outputController)
                val layout = PcmLayoutDescriptor(positions.mapIndexed { i, position -> CaptureChannel(i, position) }, PcmLayoutEvidence.TRUSTED_CALLER, 1)
                val opened = controller.openLayout(PcmLayoutRequest(request, layout)).output
                assertThrows(java.io.IOException::class.java) { controller.close(opened) }
                assertThrows(DacException::class.java) { controller.apply(policy) }
                assertThrows(DacException::class.java) { controller.openLayout(PcmLayoutRequest(request, layout)) }
            } finally { playback.release() }
        }
    }

    private fun wave(channels: Int, mask: Int): ByteArray {
        val size = 128 * channels * 4
        return ByteBuffer.allocate(68 + size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(capacity() - 8); put("WAVEfmt ".toByteArray()); putInt(40)
            putShort(0xfffe.toShort()); putShort(channels.toShort()); putInt(48000); putInt(48000 * channels * 4)
            putShort((channels * 4).toShort()); putShort(32); putShort(22); putShort(32); putInt(mask)
            put(byteArrayOf(1,0,0,0,0,0,0x10,0,0x80.toByte(),0,0,0xaa.toByte(),0,0x38,0x9b.toByte(),0x71))
            put("data".toByteArray()); putInt(size)
            repeat(128) { frame -> repeat(channels) { lane -> putInt(frame * 1000 + lane + 1) } }
        }.array()
    }

    internal class GoalOutput(private val channels: Int, private val bytesPerSample: Int = 4, private val aacThroughput: Boolean = false) : PcmOutput {
        val bytes = ByteArrayOutputStream()
        private var drained = false
        private var writes = 0
        @Volatile var zeroWriteVerified = false; private set
        @Volatile var partialWriteVerified = false; private set
        @Volatile var drainCalls = 0; private set
        @Volatile var closeCalls = 0; private set
        override val writableBytes get() = channels * bytesPerSample * if (aacThroughput) 2048 else 16
        override fun write(buffer: ByteBuffer): Int {
            val call = writes++
            if (aacThroughput && call == 0) { zeroWriteVerified = buffer.remaining() > 0; return 0 }
            val limit = if (aacThroughput && call == 1) channels * bytesPerSample * 16 else writableBytes
            val n = minOf(buffer.remaining(), limit) / (channels * bytesPerSample) * (channels * bytesPerSample)
            if (aacThroughput && call == 1) partialWriteVerified = n > 0 && n < buffer.remaining()
            val data = ByteArray(n); buffer.get(data); bytes.write(data); return n
        }
        override fun play() = Unit
        override fun pause() = Unit
        override fun flush() { drained = false }
        override fun drain() { drainCalls++; drained = true }
        override val isDrained get() = drained
        override val playedFrames get() = bytes.size().toLong() / (channels * bytesPerSample)
        override val latencyFrames get() = 0L
        override val bitPerfect = MutableStateFlow<BitPerfectState>(BitPerfectState.Unverifiable("software test transport"))
        override fun close() { closeCalls++ }
    }

    internal class GoalPlatform(channels: Int, bits: Int = 32, aacThroughput: Boolean = false) : OutputPlatform {
        private val device = goalUsbDevice()
        private val dac = DacDeviceInfo(device, 1, 2, "software test", null, "test-attachment")
        val link = GoalLink(dac, channels, bits, aacThroughput)
        override val apiLevel = 35
        override fun attachedDacs() = listOf(dac)
        var permitted = true
        override fun hasPermission(dac: DacDeviceInfo) = permitted
        override fun openDac(dac: DacDeviceInfo, config: DacConfig): DirectLink = link
        override fun activeRoute(): List<OutputRoute> = emptyList()
        override fun supportsBitPerfect(route: OutputRoute, request: StreamRequest) = false
        override fun openManaged(request: StreamRequest, route: OutputRoute?): PcmOutput = error("unexpected managed output")
        override fun probeAAudio(request: StreamRequest, config: AAudioConfig): AAudioOffer = error("unexpected AAudio")
        override fun plan(source: StreamRequest, target: StreamFormat): ConversionPlan = error("unexpected conversion")
        override fun converting(target: PcmOutput, plan: ConversionPlan): PcmOutput = error("unexpected conversion")
        override fun hotplug(): Flow<DacHotplugEvent> = MutableSharedFlow()
        override fun routeChanges(): Flow<OutputChange.RouteChanged> = MutableSharedFlow()
    }

    internal class GoalLink(override val dac: DacDeviceInfo, private val channels: Int, private val bits: Int = 32, aacThroughput: Boolean = false) : DirectLink {
        private val alt = AltSetting(1, 1, 1, AltFormat.PCM, channels, bits / 8, bits, emptyList(), listOf(48000), SyncType.SYNCHRONOUS, null, 4096, 125, UacVersion.V2, Pacing.ExplicitFeedback(0x81))
        override val capabilities = DacCapabilities(UacVersion.V2, LinkSpeed.HIGH, listOf(alt), listOf(48000), listOf(bits), listOf(channels), true, false, null, false, emptyList(), false, null, false, false)
        override val hasUsableVolume = false
        override val volume: DacVolume? = null
        override val session: DacSession? = null
        override val stream: DacStream? = null
        val output = GoalOutput(channels, bits / 8, aacThroughput)
        var opens = 0; var closes = 0
        var failClose = false
        var badMap = false
        private var pending: ConstrainedPcmFormat? = null
        override fun negotiate(request: StreamRequest): StreamFormat {
            check(request.sampleRate == 48000 && request.channels == channels && request.bitDepth == bits && request.encoding == StreamEncoding.PCM)
            return format(request, emptyList())
        }
        override fun openStream(format: StreamFormat): PcmOutput { opens++; return output }
        override fun negotiateLayout(request: StreamRequest, constraint: PcmChannelConstraint): ConstrainedPcmFormat {
            val order = constraint.positions.indices.map { if (it < 2) 1 - it else it }
            val map = order.mapIndexed { index, source -> CaptureChannel(index, constraint.positions[if (badMap && index == 0) order[1] else source]) }
            return ConstrainedPcmFormat.create(this, 1, format(request, map), constraint, order).also { pending = it }
        }
        override fun openLayout(receipt: ConstrainedPcmFormat): PcmOutput {
            check(pending === receipt); pending = null; opens++; return output
        }
        private fun format(request: StreamRequest, map: List<CaptureChannel>): StreamFormat = StreamFormat(
            1, StreamEncoding.PCM, null, request.sampleRate, channels, bits, bits / 8, channels * bits / 8, request.sampleRate,
            1, 1, 1, SyncType.SYNCHRONOUS, false, LinkSpeed.HIGH, 125, false,
            channelMap = if (map.isEmpty()) List(channels) { CaptureChannel(it, CaptureChannelPosition.UNSPECIFIED) } else map)
        override fun close() { closes++; if (failClose) throw java.io.IOException("injected retirement failure") }
    }

    companion object {
        // Android 15 UsbDevice.CREATOR parcel order: frameworks/base android-15.0.0_r1.
        // This goal-only device is an attachment identity; it is never opened by Android USB.
        private fun goalUsbDevice(): UsbDevice {
            val parcel = Parcel.obtain()
            try {
                parcel.writeString("test-attachment")
                parcel.writeInt(1); parcel.writeInt(2)
                repeat(3) { parcel.writeInt(0) }
                parcel.writeString("goal"); parcel.writeString("software test"); parcel.writeString("1.0")
                parcel.writeStrongBinder(Binder())
                parcel.writeParcelableArray(emptyArray<UsbConfiguration>(), 0)
                repeat(5) { parcel.writeInt(0) }
                parcel.setDataPosition(0)
                return UsbDevice.CREATOR.createFromParcel(parcel)
            } finally { parcel.recycle() }
        }
    }
}
