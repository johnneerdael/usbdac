package dev.usbdac.formats.essential

import dev.usbdac.sourceio.OwnedLocalInputLease
import java.io.IOException

/** Structural source receipt. Packet framing and container playback remain separate admission steps. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class SurroundContainerReceipt(
    val trackId: Long,
    val sampleEntry: String,
    val codec: String,
    val nominalRate: Int?,
    val timescale: Long,
    val packetCount: Int,
    val identityTimeline: Boolean,
    val source: dev.usbdac.sourceio.LocalResourceReceipt,
    inspectedHeadersDigest: ByteArray,
    config: ByteArray,
) {
    private val savedConfig = config.copyOf()
    private val savedDigest = inspectedHeadersDigest.copyOf()
    fun configuration(): ByteArray = savedConfig.copyOf()
    fun headerDigest(): ByteArray = savedDigest.copyOf()
}

internal enum class SurroundFirstPacketStatus { BOUND_HEADER, PROFILE_PENDING, INCONSISTENT }

internal class SurroundContainerSource(val receipt: SurroundContainerReceipt, val packets: IsoBmffAudioPacketSource) {
    /** Reads the actual first owned sample. Full stream/clock admission is a separate step. */
    fun inspectFirstPacket(): SurroundFirstPacketStatus = inspectSurroundFirstPacket(receipt.codec, receipt.nominalRate,
        receipt.configuration(), packets.read(0).bytes(), receipt.sampleEntry)
}

internal fun inspectSurroundFirstPacket(codec: String, nominalRate: Int?, config: ByteArray, data: ByteArray,
    sampleEntry: String): SurroundFirstPacketStatus {
        return when (codec) {
            "ac3" -> if (SurroundIsoAccessUnit.ac3(data, config, nominalRate)) SurroundFirstPacketStatus.BOUND_HEADER else SurroundFirstPacketStatus.INCONSISTENT
            "eac3" -> if (SurroundIsoAccessUnit.eac3(data, config, nominalRate)) SurroundFirstPacketStatus.BOUND_HEADER else SurroundFirstPacketStatus.PROFILE_PENDING
            "dts" -> {
                val core = DtsWaveCarrier.Packing.entries.firstNotNullOfOrNull { DtsWaveCarrier.inspectFrame(data, it) }
                val extension = DtsExtension.inspect(data, 0)
                val construction = ((config[13].toInt() and 255) ushr 1) and 31
                if (SurroundIsoAccessUnit.dtsCore(data, config, nominalRate, sampleEntry)) SurroundFirstPacketStatus.BOUND_HEADER
                else if (core == null && extension == null || core != null && core.wireLength > data.size ||
                    extension != null && !DtsExtension.valid(data, 0, extension) || construction == 1 && core == null)
                    SurroundFirstPacketStatus.INCONSISTENT
                else SurroundFirstPacketStatus.PROFILE_PENDING
            }
            "truehd" -> {
                if (data.size < 20 || RawMlpRegistration().inspectFirstAccessUnit(data) != "truehd" ||
                    !data.copyOfRange(8, 12).contentEquals(config.copyOfRange(0, 4)))
                    SurroundFirstPacketStatus.INCONSISTENT
                else {
                    val length = (((data[0].toInt() and 15) shl 8) or (data[1].toInt() and 255)) * 2
                    val peak = ((((data[18].toInt() and 255) shl 8) or (data[19].toInt() and 255)) shl 1) and 65535
                    val configuredPeak = ((config[4].toInt() and 255) shl 8) or (config[5].toInt() and 255)
                    if (length < 20 || length > data.size || peak != configuredPeak) SurroundFirstPacketStatus.INCONSISTENT
                    else SurroundFirstPacketStatus.BOUND_HEADER
                }
            }
            else -> SurroundFirstPacketStatus.INCONSISTENT
        }
}

/** Single-owner movie admission and immutable transfer into the selected decoder. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class IsoBmffAudioPreflight(private val owner: OwnedLocalInputLease, private val nowMillis: () -> Long,
    private val cancelled: () -> Boolean, private val deadlineMillis: Long) {
    private val receipt = owner.resourceReceipt()
    private fun active() {
        if (cancelled() || owner.isCancelled()) throw IOException("Audio movie preflight cancelled")
        owner.validateIdentity()
        if (owner.resourceReceipt() != receipt) throw SourceChangedException("Audio movie owner changed")
    }
    private val cursor = ContainerHeaderCursor(owner.grantedLength(), owner::readAt, ::active, nowMillis, deadlineMillis)
    private var result: IsoBmffAudioAdmission.Result? = null
    private var committed = false
    @Synchronized fun inspect(): IsoBmffAudioAdmission.Result {
        check(result == null && !committed)
        active()
        return IsoBmffAudioAdmission.inspect(cursor).also { active(); result = it }
    }
    @Synchronized fun commitAmr(ledger: IsoBmffAudioAdmission.Ledger): AmrMovInput {
        check(!committed && (result as? IsoBmffAudioAdmission.Result.Qualified)?.ledger === ledger)
        verifyAdmission(); committed = true
        return AmrMovInput(owner, ledger, ::active) { cursor.verifyRawEvidence() }
    }
    @Synchronized fun commitUsac(ledger: IsoBmffAudioAdmission.UsacLedger): UsacAccessUnitSource {
        check(!committed && (result as? IsoBmffAudioAdmission.Result.UsacQualified)?.ledger === ledger)
        verifyAdmission(); committed = true
        val packets = IsoBmffAudioPacketSource(owner, ledger.timescale, ledger.config, ledger.packets,
            ::active) { cursor.verifyRawEvidence() }
        return IsoBmffUsacAccessUnitSource(packets)
    }
    @Synchronized fun commitSurround(ledger: IsoBmffAudioAdmission.SurroundLedger): SurroundContainerSource {
        check(!committed && (result as? IsoBmffAudioAdmission.Result.SurroundQualified)?.ledger === ledger)
        verifyAdmission(); committed = true
        val source = SurroundContainerReceipt(ledger.trackId, ledger.config.sampleEntry, ledger.config.codec,
            ledger.config.sampleRate, ledger.timescale, ledger.packets.size, ledger.identityTimeline, receipt, cursor.evidenceDigest(), ledger.config.bytes())
        val packets = IsoBmffAudioPacketSource(owner, ledger.timescale, ledger.config.bytes(), ledger.packets,
            ::active) { cursor.verifyRawEvidence() }
        return SurroundContainerSource(source, packets)
    }
    private fun verifyAdmission() { active(); cursor.verifyRawEvidence(deadlineMillis, admission = true); active() }
}
