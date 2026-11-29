package dev.usbdac.validator

import android.content.Context
import android.hardware.usb.UsbManager
import dev.usbdac.DacConfig
import dev.usbdac.DacException
import dev.usbdac.DacErrorCode
import dev.usbdac.DacStreamStats
import dev.usbdac.DacDeviceInfo
import dev.usbdac.OutputKind
import dev.usbdac.OutputPolicy
import dev.usbdac.OutputSelector
import dev.usbdac.PcmOutput
import dev.usbdac.StreamRequest
import dev.usbdac.StartupVolume
import dev.usbdac.media3.OpenedOutput
import dev.usbdac.media3.OutputSource
import java.nio.ByteBuffer
import org.json.JSONObject

/** Prepared direct-only selector bound to a single frozen USB attachment. */
internal class FileFormatHardware(context: Context, private val device: DacDeviceInfo, val comparator: ValidatingOutputSource) : OutputSource {
    private val manager = context.getSystemService(Context.USB_SERVICE) as UsbManager
    private val selector = OutputSelector(context, OutputPolicy(force = OutputKind.DIRECT_USB, allowConversion = false,
        allowWidening = false, dacConfig = DacConfig(requireHardwareVolume = true, startupVolume = StartupVolume.Attenuate(-40.0))))
    @Volatile var retirementFailed = false
        private set
    @Volatile var everOpened = false
        private set
    @Volatile private var opening = false
    @Volatile var preparationRetired = true
        private set
    val retirementResolved: Boolean get() = !retirementFailed && !opened && !opening && preparationRetired
    @Volatile var opened = false
        private set
    @Volatile var closed = false
        private set
    @Volatile var attenuationRequested = false
        private set
    private val diagnostics = mutableListOf<JSONObject>()
    private var currentIdentity: JSONObject? = null
    @Synchronized fun diagnostics(): List<JSONObject> = diagnostics.map { JSONObject(it.toString()) }
    @Volatile var finalStats: String? = null
        private set
    @Volatile var finalPlayedFrames: Long? = null
        private set
    @Volatile var finalLatencyFrames: Long? = null
        private set
    @Volatile private var observedStats: DacStreamStats? = null
    @Volatile private var frozenStats: DacStreamStats? = null
    fun freezeDrainEvidence() { frozenStats = if (observedDrain) observedStats else null }
    @Volatile var observedDrain = false
        private set
    @Volatile var finalDrained: Boolean? = null
        private set
    @Synchronized override fun open(request: StreamRequest): OpenedOutput {
        opening = true
        return try { openPrepared(request) } finally { opening = false }
    }
    private fun openPrepared(request: StreamRequest): OpenedOutput {
        if (retirementFailed || opened) throw DacException(DacErrorCode.INVALID_STATE, "Selected output has not retired")
        val current = manager.deviceList[device.deviceName]
        if (current == null || current.deviceId != device.device.deviceId || current.vendorId != device.vendorId || current.productId != device.productId)
            throw DacException(DacErrorCode.DEVICE_LOST, "Selected attachment unavailable")
        if (!manager.hasPermission(current)) throw DacException(DacErrorCode.PERMISSION_DENIED, "Selected attachment permission lost")
        val prepared = try { selector.prepareUsb(device) } catch (error: DacException) {
            if (error.suppressed.isNotEmpty()) retirementFailed = true
            if (error.code == DacErrorCode.VOLUME_UNAVAILABLE)
                throw DacException(DacErrorCode.VOLUME_UNAVAILABLE, "safe_level_unavailable: hardware attenuation could not be verified", error)
            throw error
        }
        preparationRetired = false
        try {
            val startup = prepared.volume?.startup
            if (startup == null || startup.maxDb != -40.0 || startup.appliedDb.isEmpty() ||
                startup.appliedDb.any { !it.isFinite() || it > -40.0 })
                throw DacException(DacErrorCode.VOLUME_UNAVAILABLE, "safe_level_unavailable: all controlled channels must be verified at or below -40 dB")
            val selected = selector.open(request)
            try {
                if (selected.kind != OutputKind.DIRECT_USB || selected.session == null || selected.stream == null)
                    throw DacException(DacErrorCode.INVALID_STATE, "Selector did not return direct USB")
                if (selected.format.bytesPerFrame != request.channels * 4 || request.bitDepth != 32)
                    throw DacException(DacErrorCode.UNSUPPORTED, "Unexpected exact output geometry")
                val actual = selected.session!!.info
                if (actual.deviceName != device.deviceName || actual.device.deviceId != device.device.deviceId ||
                    actual.vendorId != device.vendorId || actual.productId != device.productId)
                    throw DacException(DacErrorCode.DEVICE_LOST, "Opened output is not the frozen attachment")
                val wire = selected.stream!!.format
                if (wire.sampleRate != request.sampleRate || wire.channels != request.channels || wire.validBits != 32 ||
                    wire.subslotBytes != 4 || wire.bytesPerFrame != request.channels * 4)
                    throw DacException(DacErrorCode.UNSUPPORTED, "Negotiated wire geometry differs from exact WAV32")
                currentIdentity = JSONObject().put("device_name", actual.deviceName).put("device_id", actual.device.deviceId)
                    .put("vendor_id", actual.vendorId).put("product_id", actual.productId).put("route", selected.kind.name)
                    .put("sample_rate", wire.sampleRate).put("channels", wire.channels).put("valid_bits", wire.validBits)
                    .put("subslot_bytes", wire.subslotBytes).put("interface", wire.interfaceNumber).put("alternate", wire.altSetting)
                    .put("endpoint", wire.endpointAddress).put("decision", selected.decision.toString())
                    .put("startup_applied_db", org.json.JSONArray(startup.appliedDb)).put("target_byte_digest", JSONObject.NULL)
                    .put("target_digest_reason", "producer boundary only; no post-conversion byte tap")
                val wrapped = object : PcmOutput by selected {
                    override fun write(buffer: ByteBuffer): Int {
                        observedDrain = false; observedStats = null; frozenStats = null
                        val start = buffer.position()
                        val before = buffer.duplicate()
                        val count = selected.write(buffer)
                        check(count >= 0 && count % selected.format.bytesPerFrame == 0 && buffer.position() - start == count)
                        before.limit(start + count)
                        comparator.compare(before)
                        return count
                    }
                    override fun flush() { selected.flush(); observedDrain = false; observedStats = null; comparator.applyPendingEpoch() }
                    override val isDrained: Boolean get() = selected.isDrained.also {
                        if (it) { observedStats = runCatching { selected.stream?.stats() }.getOrNull(); observedDrain = true }
                    }
                }
                observedDrain = false; opened = true; everOpened = true; closed = false
                return OpenedOutput(wrapped, selected.format, request, selected)
            } catch (failure: Throwable) {
                try { selected.close() } catch (cleanup: Throwable) { retirementFailed = true; failure.addSuppressed(cleanup) }
                throw failure
            }
        } finally {
            try { prepared.close(); preparationRetired = true }
            catch (error: Throwable) { retirementFailed = true; throw error }
        }
    }
    @Synchronized override fun close(output: OpenedOutput) {
        try {
            finalPlayedFrames = frozenStats?.playedFrames ?: runCatching { output.output.playedFrames }.getOrNull()
            finalLatencyFrames = frozenStats?.latencyFrames ?: runCatching { output.output.latencyFrames }.getOrNull()
            finalDrained = if (frozenStats != null) true else runCatching { output.output.isDrained }.getOrNull()
            val stats = frozenStats ?: runCatching { output.selected?.stream?.stats() }.getOrNull()
            finalStats = stats?.toString()
            val record = currentIdentity ?: JSONObject().put("identity_missing", true)
            record.put("drained", finalDrained).put("played_frames", finalPlayedFrames).put("latency_frames", finalLatencyFrames)
            if (stats != null) record.put("frames_written", stats.framesWritten).put("frames_completed", stats.framesCompleted)
                .put("completed_transfers", stats.completedTransfers).put("lost_frames", stats.lostFrames)
                .put("underruns", stats.underruns).put("urb_timeouts", stats.urbTimeouts)
                .put("feedback_errors", stats.feedbackErrors).put("feedback_reports", stats.feedbackReports)
            output.output.close(); closed = true; opened = false
            record.put("retired", true); diagnostics.add(record); currentIdentity = null; frozenStats = null
        }
        catch (error: Throwable) { retirementFailed = true; throw error }
    }
    override fun takeLookAgain() = false
    override fun setVolumeMultiplier(multiplier: Float) { if (multiplier < 1f) attenuationRequested = true }
}
