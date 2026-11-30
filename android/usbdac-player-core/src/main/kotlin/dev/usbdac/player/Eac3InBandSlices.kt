package dev.usbdac.player

import androidx.media3.common.util.UnstableApi
import dev.usbdac.CaptureChannelPosition
import java.io.IOException

/** Original selected-source member; timestamps/receipt stay attached to the original frame. */
@UnstableApi
internal class Eac3InBandMember(bytes: ByteArray, val sourceOrdinal: Long, val timeUs: Long, val flags: Int) {
    private val original = bytes.copyOf()
    val frame = Eac3FrameSyntax.parseFrame(original).also {
        if (it.offset != 0 || it.length != original.size) throw IOException("eac3_inband_member_extent")
    }
    fun bytes(): ByteArray = original.copyOf()
}

/** Groups witnessed members only. A read gap, PES end or segment EOF never closes a slice. */
@UnstableApi
internal class Eac3InBandSlices {
    data class Lane(val role: CaptureChannelPosition, val bank: Int, val codedChannel: Int, val memberOrdinal: Long,
        val replacementOf: Long?)
    data class Slice(val members: List<Eac3InBandMember>, val lanes: List<Lane>, val rate: Int, val frames: Int)
    private val pending = ArrayList<Eac3InBandMember>()
    private var previousOrdinal = -1L
    private var topology: List<List<Any?>>? = null
    private var ended = false
    fun accept(member: Eac3InBandMember): Slice? {
        val expected = if (previousOrdinal < 0) null else try { Math.addExact(previousOrdinal, 1) }
            catch (_: ArithmeticException) { throw IOException("eac3_inband_membership_gap") }
        if (ended || member.sourceOrdinal < 0 || (expected != null && member.sourceOrdinal != expected))
            throw IOException("eac3_inband_membership_gap")
        previousOrdinal = member.sourceOrdinal
        val frame = member.frame
        if (frame.type == 0) {
            if (frame.id != 0) throw IOException("eac3_independent_program_unqualified")
            val closed = if (pending.isEmpty()) null else close()
            pending.add(member)
            return closed
        }
        if (frame.type != 1 || pending.isEmpty() || pending.size > 8 || frame.id != pending.size - 1)
            throw IOException("eac3_dependent_association")
        val independent = pending.first().frame
        if (frame.rate != independent.rate || frame.blocks != independent.blocks) throw IOException("eac3_dependent_geometry")
        pending.add(member)
        return null
    }
    /** Only actual source EOS may close the final proven complete member set. */
    fun finish(): Slice? {
        if (ended) throw IOException("eac3_inband_after_eos")
        ended = true
        return if (pending.isEmpty()) null else close()
    }
    private fun close(): Slice {
        val first = pending.firstOrNull()?.frame ?: throw IOException("eac3_empty_slice")
        if (pending.sumOf { it.frame.length } > 36864) throw IOException("eac3_inband_bounds")
        val identity = pending.map { m -> m.frame.let { listOf(it.type, it.id, it.rate, it.acmod, it.lfe, it.bsid, it.chanmap, it.codedRoles) } }
        if (topology != null && topology != identity) throw IOException("eac3_inband_topology_changed")
        val lanes = linkedMapOf<CaptureChannelPosition, Lane>()
        pending.forEachIndexed { memberIndex, member ->
            val frame = member.frame
            frame.codedRoles.forEachIndexed { channel, role ->
                val prior = lanes[role]
                if (prior != null && prior.bank != 0) throw IOException("eac3_conflicting_dependent_role")
                lanes[role] = Lane(role, if (memberIndex == 0) 0 else frame.id + 1, channel,
                    member.sourceOrdinal, prior?.memberOrdinal)
            }
        }
        if (lanes.size !in 1..16) throw IOException("eac3_inband_layout_unqualified")
        if (topology == null) topology = identity
        return Slice(pending.toList(), lanes.values.toList(), first.rate, first.blocks * 256).also { pending.clear() }
    }
}
