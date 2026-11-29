package dev.usbdac

import dev.usbdac.internal.VolumeBackend
import dev.usbdac.internal.VolumeOp
import dev.usbdac.internal.VolumeWriteQueue
import dev.usbdac.internal.logWarning
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.Executor

/**
 * The DAC's volume as read back from the device.
 *
 * @property db The level in dB. [Double.NEGATIVE_INFINITY] when the DAC reports the UAC silence code
 *   (a CUR of 0x8000, UAC1 §5.2.2.4.3.2 and UAC2 §5.2.5.7.2), and for the silent minimum of a
 *   min-mute or linear-amplitude quirk. [VolumeRange] bounds stay finite.
 * @property fraction Position on the 0..1 curve. 0 is the DAC's minimum; anything above 0 spans
 *   `max(minimum, -80 dB)` to the maximum, linearly in dB, so a DAC whose minimum is -127 dB does
 *   not spend most of a slider on inaudible levels. A level below -80 dB reads as 0.0 but keeps its exact [db].
 * @property muted `null` when the DAC has no writable mute, or its read-back failed.
 */
public data class VolumeState(val db: Double, val fraction: Double, val muted: Boolean?)

/**
 * What [UsbDac.open] did with the DAC's level before any stream could start
 * (see [DacConfig.startupVolume]). The lists hold one entry per controlled channel, in channel
 * order (a single entry for a DAC with one master control).
 *
 * @property originalDb The level each channel had before the library first touched it, in dB:
 *   what [DacVolume.handBack] restores.
 * @property appliedDb The level each channel has now that the start-up step is done.
 * @property limitDb The quietest original channel. An app that restores a level it remembered for
 *   this DAC should not go above it without the user's action: it is how loud the DAC itself was
 *   when it connected.
 * @property attenuated [appliedDb] is below [originalDb] on some channel.
 * @property clampedToMinimum The ceiling was below the DAC's minimum, so the channels went to the minimum.
 * @property maxDb The ceiling that was asked for; `null` for [StartupVolume.Keep].
 */
public data class StartupVolumeReport(
    val originalDb: List<Double>,
    val appliedDb: List<Double>,
    val limitDb: Double,
    val attenuated: Boolean,
    val clampedToMinimum: Boolean,
    val maxDb: Double?,
)

/**
 * The volume control a [DacVolume] drives now.
 *
 * @property range The range of the control, in dB.
 * @property hasMute Every Feature Unit of the route has a writable mute.
 * @property startup What the start-up step did on this route, before anything could play through it.
 */
public data class VolumeControlInfo(
    val range: VolumeRange,
    val hasMute: Boolean,
    val startup: StartupVolumeReport,
)

/**
 * The DAC's hardware volume (the volume and mute of the Feature Units on the stream's playback
 * paths, driven together; see docs/sdk/controls.md).
 *
 * This is the volume to use with direct USB output: it changes the level in the DAC and leaves
 * the samples untouched, so the stream stays bit-perfect. Android's system volume does not
 * reach a direct USB stream.
 *
 * It works with or without a stream, for as long as the [DacSession] is open.
 *
 * ### The route follows the stream
 * The Feature Units the volume drives are the ones on the paths of the stream in use, so a stream
 * that plays to another terminal can change them. The handle follows: after each stream opens,
 * [control] (and [range], [hasMute], [startup] and [state]) describe the route that stream
 * installed. [control] is `null` while the stream's terminal has no usable volume; writes then fail
 * with [DacEvent.VolumeWriteFailed], and [range], [hasMute] and [startup] keep the last route's
 * values. [knownState] is `null` whenever the level of the route in use is not known: there is no
 * route, or the new route's level could not be read. A UI that shows a level should show
 * [knownState]; [state] is then never quieter than the route may play (see [state]).
 *
 * ### Threading
 * [setDb], [setFraction], [step] and [setMute] return at once from any thread, including the main
 * thread. Each is a USB control transfer (milliseconds, up to a 1 s timeout), so the writes are
 * queued and run one at a time on a library thread. A burst of absolute values collapses to its
 * last value, which is always applied, so a slider can call [setFraction] on every move. A failed
 * write is reported as [DacEvent.VolumeWriteFailed] on [DacSession.events]. After the session is
 * closed these calls do nothing. [refresh] and [handBack] block; call them off the main thread.
 */
public class DacVolume internal constructor(
    private val backend: VolumeBackend,
    range: VolumeRange,
    hasMute: Boolean,
    initial: VolumeState,
    startup: StartupVolumeReport,
    executor: Executor,
    private val onWriteFailed: (DacException) -> Unit,
) {
    private val deviceLock = Any()
    private val mutableState = MutableStateFlow(initial)
    private val mutableKnownState = MutableStateFlow<VolumeState?>(initial)
    private val mutableControl = MutableStateFlow<VolumeControlInfo?>(VolumeControlInfo(range, hasMute, startup))

    @Volatile
    private var lastControl = VolumeControlInfo(range, hasMute, startup)

    /** The control the volume drives now, or `null` while the stream's terminal has none. */
    public val control: StateFlow<VolumeControlInfo?> get() = mutableControl

    /** Whether there is a usable control now ([control] is not `null`). */
    public val available: Boolean get() = mutableControl.value != null

    /** The range of the control, in dB (the last route's while [control] is `null`). */
    public val range: VolumeRange get() = lastControl.range

    /** The DAC has a writable mute on every unit of the route (the last route's while [control] is `null`). */
    public val hasMute: Boolean get() = lastControl.hasMute

    /**
     * What the library did with the DAC's level before anything could play through the route
     * (the last route's while [control] is `null`).
     */
    public val startup: StartupVolumeReport get() = lastControl.startup

    @Volatile
    private var closed = false

    private val queue = VolumeWriteQueue(executor) { op ->
        if (!closed) {
            try {
                val result = synchronized(deviceLock) { apply(op) }
                publish(result)
            } catch (error: DacException) {
                onWriteFailed(error)
            } catch (error: RuntimeException) {
                onWriteFailed(DacException(DacErrorCode.UNKNOWN, error.message ?: error.toString(), error))
            }
        }
    }

    /**
     * The last level read back from the DAC. It follows this library's writes, [refresh], and,
     * while a stream is open, a change the DAC reports on its status interrupt endpoint (a knob or
     * button, see [DacEvent.VolumeChanged]). A knob on a DAC that reports nothing is only noticed
     * by [refresh].
     *
     * After a stream installs another route whose level cannot be read, or the DAC reports a change
     * whose read-back fails, this is the route's loudest level ([VolumeRange.maxDb], fraction 1.0,
     * `muted` `null`), never the earlier level, which may be quieter than the DAC plays now;
     * [knownState] is then `null`. While there
     * is no route ([control] is `null`), this keeps the last level read and [knownState] is `null`.
     */
    public val state: StateFlow<VolumeState> get() = mutableState

    /**
     * The level of the route in use as read back from the DAC, or `null` while it is not known:
     * no route is installed, the route a stream installed could not be read, or the DAC reported a
     * change that could not be read back. It becomes known
     * again with the next write, [refresh] or reported change. Equal to [state] whenever it is not
     * `null`.
     */
    public val knownState: StateFlow<VolumeState?> get() = mutableKnownState

    /** The level the DAC had before the library first changed it, if every channel agreed. */
    public val originalDb: Double? get() = backend.originalDb()

    /** Sets the level in dB. Clamped to [range] and snapped to the nearest step the DAC supports. */
    public fun setDb(db: Double) {
        queue.submit(VolumeOp.SetDb(db))
    }

    /** Sets the level on the 0..1 curve described at [VolumeState.fraction]. */
    public fun setFraction(fraction: Double) {
        queue.submit(VolumeOp.SetFraction(fraction.coerceIn(0.0, 1.0)))
    }

    /**
     * Moves the level by 1/[steps] of the 0..1 curve (a [steps] of 0 or less means [DEFAULT_STEPS]),
     * and by at least one DAC step, up (`direction` > 0) or down (`direction` < 0). At either end the level stays. Repeated
     * identical steps are merged, and at most a bounded number wait behind a slow write.
     */
    public fun step(direction: Int, steps: Int = DEFAULT_STEPS) {
        if (direction == 0) return
        val size = if (steps <= 0) DEFAULT_STEPS else steps.coerceAtMost(MAX_STEPS)
        queue.submit(VolumeOp.Step(if (direction > 0) 1 else -1, size, 1))
    }

    /** Mutes or unmutes. Does nothing useful when [hasMute] is false: the write fails and is reported. */
    public fun setMute(muted: Boolean) {
        queue.submit(VolumeOp.SetMute(muted))
    }

    /** Reads the level from the DAC (blocking) and updates [state]. Use it to notice a physical knob. */
    public fun refresh(): VolumeState = synchronized(deviceLock) {
        checkOpen()
        backend.get().also(::publish)
    }

    /**
     * Writes the original level back (blocking) and forgets it. Pending writes are dropped first.
     * Returns whether a level was written. [DacSession.close] does this by default.
     */
    public fun handBack(): Boolean {
        queue.clear()
        return synchronized(deviceLock) {
            checkOpen()
            backend.handBack()
        }
    }

    internal fun close() {
        closed = true
        queue.clear()
    }

    /** The level [state] shows was not read from the DAC (a route whose first read failed). */
    internal fun markLevelUnknown() {
        mutableKnownState.value = null
    }

    /** VOL-10: a [DacEvent.VolumeChanged] the native side sent (a write, or a change the DAC reported). */
    internal fun observe(state: VolumeState) {
        if (!closed) publish(state)
    }

    /**
     * VOL-10 (whole-Low-wave review): the DAC reported a change and the native re-read failed, so
     * the native side forgot its level (`volume_hw.rs` `refresh_notified_volume`). [state] becomes
     * the route's upper bound and [knownState] `null`, as for a route whose first read fails
     * (VOL2-4 residual): the older level may be quieter than the DAC now plays.
     */
    internal fun observeLevelUnknown() {
        if (closed) return
        mutableState.value = unknownLevel(lastControl.range)
        mutableKnownState.value = null
    }

    /** A level read back from the DAC: shown, and known. */
    private fun publish(state: VolumeState) {
        mutableState.value = state
        mutableKnownState.value = state
    }

    /**
     * VOL2-4 (second grounding pass): reads the control the native side has installed now (a
     * stream picks its own route, `stream_open.rs` then `refresh_stream_volume_control`) and, when
     * there is one, its level, so [range], [hasMute], [startup] and [state] describe the route in
     * use. Blocking; the session calls it after a stream opens.
     *
     * VOL2-4 residual: when the level read fails, the previous route's level is not kept on show
     * (it may be quieter than the new route plays). [state] becomes the new route's upper bound
     * ([unknownLevel]) and [knownState] `null`, as the native side counts a level it could not read
     * at the louder bound (docs/sdk/decisions-volume.md). Without a route, [knownState] is `null`.
     */
    internal fun followRoute() {
        synchronized(deviceLock) {
            if (closed) return
            val now = backend.control()
            if (now != null) {
                lastControl = now
                try {
                    publish(backend.get())
                } catch (error: DacException) {
                    logWarning("reading the volume of the new route failed", error)
                    mutableState.value = unknownLevel(now.range)
                    mutableKnownState.value = null
                }
            } else {
                mutableKnownState.value = null
            }
            mutableControl.value = now
        }
    }

    private fun checkOpen() {
        if (closed) throw DacException(DacErrorCode.INVALID_STATE, "the session is closed")
    }

    private fun apply(op: VolumeOp): VolumeState = when (op) {
        is VolumeOp.SetDb -> backend.setDb(op.db)
        is VolumeOp.SetFraction -> backend.setFraction(op.fraction)
        is VolumeOp.SetMute -> backend.setMute(op.muted)
        is VolumeOp.Step -> {
            var result = backend.step(op.direction, op.steps)
            repeat(op.count - 1) { result = backend.step(op.direction, op.steps) }
            result
        }
    }

    public companion object {
        /** Default size of a [step]: 1/16 of the curve. */
        public const val DEFAULT_STEPS: Int = 16

        private const val MAX_STEPS = 255
    }
}

/**
 * The session's volume handle after a stream opened (VOL2-4): [current] follows the route
 * installed now, or, when the session had none, a handle is made if a stream's own discovery found
 * one. Once made, the same handle is kept, so a collector of its flows keeps working.
 */
internal fun followVolumeRoute(
    current: DacVolume?,
    backend: VolumeBackend,
    executor: Executor,
    onWriteFailed: (DacException) -> Unit,
): DacVolume? {
    if (current != null) {
        current.followRoute()
        return current
    }
    val control = backend.control() ?: return null
    // VOL2-4 residual: a route whose first read fails still gets its handle, at its upper bound.
    val initial = try {
        backend.get()
    } catch (error: DacException) {
        logWarning("reading the volume of the route failed", error)
        null
    }
    return DacVolume(
        backend = backend,
        range = control.range,
        hasMute = control.hasMute,
        initial = initial ?: unknownLevel(control.range),
        startup = control.startup,
        executor = executor,
        onWriteFailed = onWriteFailed,
    ).also { if (initial == null) it.markLevelUnknown() }
}

/**
 * The event a session publishes for one native device event, after its volume handle has seen it
 * (VOL-10): a [DacEvent.VolumeChanged] updates [volume]; a VOLUME_LEVEL_UNKNOWN (type 10, the DAC
 * reported a change whose read-back failed) marks [volume]'s level unknown and is not published,
 * since no level was read.
 */
internal fun sessionDeviceEvent(type: Int, a: Long, b: Double, message: String?, volume: DacVolume?): DacEvent? {
    if (type == EventType.VOLUME_LEVEL_UNKNOWN) {
        volume?.observeLevelUnknown()
        return null
    }
    val event = decodeEvent(type, a, b, message)
    if (event is DacEvent.VolumeChanged) volume?.observe(event.state)
    return event
}

/**
 * What [DacVolume.state] shows for a route whose level could not be read: its loudest level, so a
 * display is never quieter than the DAC may play, with the mute state unknown.
 */
internal fun unknownLevel(range: VolumeRange): VolumeState =
    VolumeState(db = range.maxDb, fraction = 1.0, muted = null)
