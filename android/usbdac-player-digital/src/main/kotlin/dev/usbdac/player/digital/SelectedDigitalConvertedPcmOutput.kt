package dev.usbdac.player.digital

import dev.usbdac.ConvertingOutput
import dev.usbdac.PcmOutput
import dev.usbdac.PlayerPcmContinuationTarget
import dev.usbdac.PlayerPcmPump
import dev.usbdac.PlayerPcmOriginProcessor
import dev.usbdac.PlayerPcmWriteReceipt
import dev.usbdac.WriteFormat
import dev.usbdac.media3.PcmPhysicalWriteResult
import dev.usbdac.media3.PcmTargetContextIssuer
import dev.usbdac.media3.PcmTargetWriteContext
import dev.usbdac.media3.PcmWriteStorageAuthority
import dev.usbdac.media3.PlayerPcmOutputWriteContext
import dev.usbdac.player.AudioOutputPcmTarget
import java.nio.ByteBuffer

/** Converts only under explicit policy; physical receipts remain target-domain evidence. */
internal class SelectedDigitalConvertedPcmOutput(private val converter: ConvertingOutput,
    private val target: AudioOutputPcmTarget, private val targetFormat: WriteFormat,
    private val current: () -> Boolean) : PcmOutput by converter, PlayerPcmOutputWriteContext, PlayerPcmPump, PlayerPcmOriginProcessor {
    private var context: PcmTargetWriteContext? = null
    private var initial: PcmTargetWriteContext? = null
    private var issuer: PcmTargetContextIssuer? = null
    private var installed = false
    private var failed = false
    override fun bindPlayerPcmWrite(context: PcmTargetWriteContext) {
        check(!failed && current() && context.storageAuthority == PcmWriteStorageAuthority.LEDGER_OWNED)
        val old = initial
        if (old == null) {
            initial = context
            issuer = PcmTargetContextIssuer(context.anchorUs, 0, Any(), context.occurrence, context.numeric, context.processedLayout, current)
        } else check(context.sameOutputEpoch(old) && context.numeric == old.numeric && context.processedLayout == old.processedLayout)
        check(this.context == null); this.context = context
        if (!installed) {
            val bound = object : PlayerPcmContinuationTarget {
                override val output: PcmOutput get() = target
                override val format: WriteFormat get() = targetFormat
                override fun isCurrent() = current()
                override fun prepareWrite(buffer: ByteBuffer, block: dev.usbdac.PlayerPcmGeneratedBlock) {
                    checkNotNull(issuer).bind(target, buffer, block)
                }
                override fun lastWriteReceipt() = target.lastPlayerPhysicalWrite()?.let { PlayerPcmWriteReceipt(it.acceptedBytes, it.acceptanceCertain) }
            }
            converter.bindPlayerGeneratedTarget(bound); installed = true
        }
    }
    override fun write(buffer: ByteBuffer): Int {
        val currentContext = checkNotNull(context); context = null
        check(!failed && current() && currentContext.matchesOfferedBuffer(buffer))
        return try { converter.write(buffer) } catch (failure: Throwable) { failed = true; throw failure }
    }
    // Converter ingestion is not a physical acceptance receipt for the source block.
    override fun lastPlayerPhysicalWrite(): PcmPhysicalWriteResult? = null
    fun progress(): dev.usbdac.PlayerPcmProgress = converter.playerProgress()
    override fun pendingUnacceptedBytes(): Int? = null
    override fun hasUnacceptedPlayerPcm(): Boolean = converter.hasUnacceptedPlayerPcm()
    override fun processOwnedPcm(input: ByteBuffer): dev.usbdac.PlayerPcmProcessResult {
        val currentContext = checkNotNull(context); context = null
        check(!failed && current() && installed && currentContext.matchesOfferedBuffer(input))
        return try { converter.processOwnedPcm(input) } catch (failure: Throwable) { failed = true; throw failure }
    }
    override fun originTransformProgress(): dev.usbdac.PlayerPcmProgress = converter.originTransformProgress()
    override fun originTransformFrontier(): dev.usbdac.PlayerPcmTransformFrontier = converter.originTransformFrontier()
    override fun pumpPlayerPcm(maxWireFrames: Int) { check(!failed && current()); converter.pumpPlayerPcm(maxWireFrames) }
    override fun flush() { check(!failed); converter.flush(); context = null; initial = null; issuer = null }
    override fun close() { converter.close() }
}
