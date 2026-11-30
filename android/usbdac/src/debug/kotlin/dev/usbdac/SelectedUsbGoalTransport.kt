package dev.usbdac

import android.hardware.usb.UsbConfiguration
import android.hardware.usb.UsbDevice
import android.os.Binder
import android.os.Parcel
import dev.usbdac.internal.AAudioOffer
import dev.usbdac.internal.DirectLink
import dev.usbdac.internal.OutputPlatform
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow

/** Private-goal software transport. No session, native receipt, or physical DAC is fabricated. */
public class SelectedUsbGoalTransport {
    private val device: UsbDevice = Parcel.obtain().let { parcel ->
        try {
            // android-15.0.0_r1 UsbDevice.CREATOR parcel order.
            parcel.writeString("selected-rust-goal"); parcel.writeInt(1); parcel.writeInt(2)
            repeat(3) { parcel.writeInt(0) }
            parcel.writeString("goal"); parcel.writeString("software"); parcel.writeString("1.0")
            parcel.writeStrongBinder(Binder()); parcel.writeParcelableArray(emptyArray<UsbConfiguration>(), 0)
            repeat(5) { parcel.writeInt(0) }; parcel.setDataPosition(0)
            UsbDevice.CREATOR.createFromParcel(parcel)
        } finally { parcel.recycle() }
    }
    private val dac: DacDeviceInfo = DacDeviceInfo(device, 1, 2, "software goal", null, "selected-rust-goal")
    private val lock: Any = Any()
    private val accepted: ByteArrayOutputStream = ByteArrayOutputStream()
    @Volatile public var permitted: Boolean = true
    @Volatile public var attached: Boolean = true
    @Volatile public var opens: Int = 0; private set
    @Volatile public var closes: Int = 0; private set
    /** Snapshot accepted PCM bytes, not a physical-output measurement. */
    public fun acceptedBytes(): ByteArray = synchronized(lock) { accepted.toByteArray() }
    /** Create the real selector over this goal-local link. */
    public fun selector(policy: OutputPolicy): OutputSelector = OutputSelector(Platform(), policy)

    private inner class Platform : OutputPlatform {
        override val apiLevel: Int = 35
        override fun attachedDacs(): List<DacDeviceInfo> = if (attached) listOf(dac) else emptyList()
        override fun hasPermission(dac: DacDeviceInfo): Boolean = permitted
        override fun openDac(dac: DacDeviceInfo, config: DacConfig): DirectLink = Link()
        override fun activeRoute(): List<OutputRoute> = emptyList()
        override fun supportsBitPerfect(route: OutputRoute, request: StreamRequest): Boolean = false
        override fun openManaged(request: StreamRequest, route: OutputRoute?): PcmOutput = error("unexpected managed output")
        override fun probeAAudio(request: StreamRequest, config: AAudioConfig): AAudioOffer = error("unexpected AAudio")
        override fun plan(source: StreamRequest, target: StreamFormat): ConversionPlan = error("goal has no converter")
        override fun converting(target: PcmOutput, plan: ConversionPlan): PcmOutput = error("goal has no converter")
        override fun hotplug(): Flow<DacHotplugEvent> = MutableSharedFlow()
        override fun routeChanges(): Flow<OutputChange.RouteChanged> = MutableSharedFlow()
    }
    private inner class Link : DirectLink {
        override val dac: DacDeviceInfo get() = this@SelectedUsbGoalTransport.dac
        override val hasUsableVolume: Boolean = false
        override val volume: DacVolume? = null
        override val session: DacSession? = null
        override val stream: DacStream? = null
        override val capabilities: DacCapabilities = DacCapabilities(UacVersion.V2, LinkSpeed.HIGH,
            listOf(1, 2, 6, 8).map { channels -> AltSetting(1, channels, 1, AltFormat.PCM, channels, 4, 32,
                emptyList(), listOf(48000), SyncType.SYNCHRONOUS, null, 4096, 125, UacVersion.V2, Pacing.ExplicitFeedback(0x81)) },
            listOf(48000), listOf(32), listOf(1, 2, 6, 8), true, false, null, false, emptyList(), false, null, false, false)
        private var pending: ConstrainedPcmFormat? = null
        override fun negotiate(request: StreamRequest): StreamFormat = format(request, emptyList())
        override fun negotiateLayout(request: StreamRequest, constraint: PcmChannelConstraint): ConstrainedPcmFormat {
            val order = constraint.positions.indices.map { if (it < 2) 1 - it else it }
            val map = order.mapIndexed { index, source -> CaptureChannel(index, constraint.positions[source]) }
            return ConstrainedPcmFormat.create(this, 1, format(request, map), constraint, order).also { pending = it }
        }
        override fun openLayout(receipt: ConstrainedPcmFormat): PcmOutput {
            check(pending === receipt); pending = null
            return openStream(receipt.format)
        }
        override fun openStream(format: StreamFormat): PcmOutput {
            opens++
            return GoalOutput(format.channels)
        }
        private fun format(request: StreamRequest, map: List<CaptureChannel>): StreamFormat = StreamFormat(
            1, StreamEncoding.PCM, null, request.sampleRate, request.channels, 32, 4, request.channels * 4,
            request.sampleRate, 1, request.channels, 1, SyncType.SYNCHRONOUS, false, LinkSpeed.HIGH, 125, false,
            channelMap = if (map.isEmpty()) List(request.channels) { CaptureChannel(it, CaptureChannelPosition.UNSPECIFIED) } else map)
        override fun close() { closes++ }
    }
    private inner class GoalOutput(private val channels: Int) : PcmOutput {
        private var drained: Boolean = false
        private var frames: Long = 0
        override val writableBytes: Int get() = channels * 4 * 16
        override fun write(buffer: ByteBuffer): Int {
            val count = minOf(buffer.remaining(), writableBytes) / (channels * 4) * (channels * 4)
            val data = ByteArray(count); buffer.get(data)
            synchronized(lock) { accepted.write(data) }; frames += count / (channels * 4)
            return count
        }
        override fun play(): Unit = Unit
        override fun pause(): Unit = Unit
        override fun flush() { drained = false; frames = 0 }
        override fun drain() { drained = true }
        override val isDrained: Boolean get() = drained
        override val playedFrames: Long get() = frames
        override val latencyFrames: Long get() = 0
        override val bitPerfect: MutableStateFlow<BitPerfectState> = MutableStateFlow(BitPerfectState.Unverifiable("software goal"))
        override fun close(): Unit = Unit
    }
}
