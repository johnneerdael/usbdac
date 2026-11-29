package dev.usbdac.player

import androidx.media3.common.util.UnstableApi
import dev.usbdac.CaptureChannelPosition as Role
import java.io.IOException

/** Source-neutral exact-syncframe E-AC-3 geometry and coded-role parser. */
@UnstableApi
object Eac3FrameSyntax {
    data class Frame(val offset: Int, val length: Int, val type: Int, val id: Int,
        val blocks: Int, val rate: Int, val acmod: Int, val lfe: Boolean, val bsid: Int, val chanmap: Int?,
        val codedRoles: List<Role>)
    private class Bits(private val bytes: ByteArray, start: Int, private val end: Int) {
        private var bit = start * 8
        fun read(n: Int): Int {
            if (n < 0 || bit > end * 8 - n) throw IOException("eac3_truncated_bsi")
            var result = 0
            repeat(n) { result = (result shl 1) or ((bytes[bit / 8].toInt() ushr (7 - bit % 8)) and 1); bit++ }
            return result
        }
    }
    private val base = arrayOf(
        listOf(Role.FRONT_LEFT, Role.FRONT_RIGHT), listOf(Role.FRONT_CENTER),
        listOf(Role.FRONT_LEFT, Role.FRONT_RIGHT), listOf(Role.FRONT_LEFT, Role.FRONT_CENTER, Role.FRONT_RIGHT),
        listOf(Role.FRONT_LEFT, Role.FRONT_RIGHT, Role.BACK_CENTER),
        listOf(Role.FRONT_LEFT, Role.FRONT_CENTER, Role.FRONT_RIGHT, Role.BACK_CENTER),
        listOf(Role.FRONT_LEFT, Role.FRONT_RIGHT, Role.SIDE_LEFT, Role.SIDE_RIGHT),
        listOf(Role.FRONT_LEFT, Role.FRONT_CENTER, Role.FRONT_RIGHT, Role.SIDE_LEFT, Role.SIDE_RIGHT))
    private val map = arrayOf(
        listOf(Role.FRONT_LEFT), listOf(Role.FRONT_CENTER), listOf(Role.FRONT_RIGHT), listOf(Role.SIDE_LEFT), listOf(Role.SIDE_RIGHT),
        listOf(Role.FRONT_LEFT_OF_CENTER, Role.FRONT_RIGHT_OF_CENTER), listOf(Role.BACK_LEFT, Role.BACK_RIGHT), listOf(Role.BACK_CENTER),
        listOf(Role.TOP_CENTER), listOf(Role.SURROUND_DIRECT_LEFT, Role.SURROUND_DIRECT_RIGHT),
        listOf(Role.WIDE_LEFT, Role.WIDE_RIGHT), listOf(Role.TOP_FRONT_LEFT, Role.TOP_FRONT_RIGHT), listOf(Role.TOP_FRONT_CENTER),
        listOf(Role.TOP_BACK_LEFT, Role.TOP_BACK_RIGHT), listOf(Role.LOW_FREQUENCY_2), listOf(Role.LOW_FREQUENCY))
    /** Parse exactly one frame at a proven boundary; no syncword scanning. */
    fun parseFrame(bytes: ByteArray, offset: Int = 0): Frame {
        if (offset < 0 || bytes.size - offset < 6 || bytes[offset] != 0x0b.toByte() || bytes[offset + 1] != 0x77.toByte()) throw IOException("eac3_sync")
        val size = ((((bytes[offset + 2].toInt() and 7) shl 8) or (bytes[offset + 3].toInt() and 255)) + 1) * 2
        if (size !in 6..4096 || size > bytes.size - offset) throw IOException("eac3_frame_extent")
        val bits = Bits(bytes, offset + 2, offset + size)
        val type = bits.read(2); val id = bits.read(3); bits.read(11)
        val fscod = bits.read(2)
        val rate: Int; val blocks: Int
        if (fscod == 3) { val sub = bits.read(2); if (sub == 3) throw IOException("eac3_rate"); rate = intArrayOf(24000,22050,16000)[sub]; blocks = 6 }
        else { rate = intArrayOf(48000,44100,32000)[fscod]; blocks = intArrayOf(1,2,3,6)[bits.read(2)] }
        val mode = bits.read(3); val lfe = bits.read(1) != 0; val bsid = bits.read(5)
        if (bsid !in 11..16) throw IOException("eac3_geometry")
        repeat(if (mode == 0) 2 else 1) { bits.read(5); if (bits.read(1) != 0) bits.read(8) }
        var chanmap: Int? = null
        if (type == 1 && bits.read(1) != 0) chanmap = bits.read(16)
        val roles = if (chanmap == null) base[mode] + if (lfe) listOf(Role.LOW_FREQUENCY) else emptyList()
            else buildList { for (index in 0..15) if (chanmap and (1 shl (15-index)) != 0) addAll(map[index]) }
        val count = base[mode].size + if (lfe) 1 else 0
        if (roles.size != count || roles.distinct().size != roles.size) throw IOException("eac3_channel_map_unqualified")
        return Frame(offset, size, type, id, blocks, rate, mode, lfe, bsid, chanmap, roles)
    }
}
