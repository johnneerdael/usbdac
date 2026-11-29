package dev.usbdac.formats.essential

import dev.usbdac.CaptureChannelPosition as Role
import dev.usbdac.player.Eac3EncodedAccessUnitProof
import java.io.IOException
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Exact ISO sample grouping; no sync scanning and no inferred dependent duration. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal object AdaptiveEac3AccessUnits {
    data class Lane(val role: Role, val frameOffset: Int, val bank: Int, val codedChannel: Int,
        val replacementOf: Int?)
    data class Slice(val frames: List<dev.usbdac.player.Eac3FrameSyntax.Frame>, val lanes: List<Lane>)
    data class Unit(val bytes: ByteArray, val rate: Int, val roles: Set<Role>, val blocks: Int,
        val dependentCount: Int, val sliceFrames: List<Int>, val convention: String, val joc: Boolean,
        val slices: List<Slice>)
    data class IsoIdentity(val sourceGeneration: Long, val trackId: Long, val descriptionIndex: Int, val initializationDigest: ByteArray) {
        init { require(sourceGeneration >= 0 && trackId > 0 && descriptionIndex > 0 && initializationDigest.size == 32) }
        fun configuration(dec3: ByteArray): ByteArray = ByteBuffer.allocate(56 + dec3.size).order(ByteOrder.LITTLE_ENDIAN)
            .put("E3IS".toByteArray()).putLong(sourceGeneration).putLong(trackId).putInt(descriptionIndex)
            .put(initializationDigest).put(dec3).array()
    }
    fun nativePlan(unit: Unit, identity: IsoIdentity, timeNumerator: Int, timeDenominator: Int, slicePts: List<Long>): ByteArray {
        if (timeNumerator <= 0 || timeDenominator <= 0 || slicePts.size != unit.slices.size)
            throw IOException("eac3_plan_timing")
        val count = unit.slices.sumOf { it.frames.size }
        val out = ByteBuffer.allocate(72 + count * 48 + unit.slices.size * 16).order(ByteOrder.LITTLE_ENDIAN)
        out.put("UEP3".toByteArray()).putInt(count).putInt(unit.slices.size).putInt(timeNumerator).putInt(timeDenominator)
            .putLong(identity.sourceGeneration).putLong(identity.trackId).putInt(identity.descriptionIndex).put(identity.initializationDigest)
        for (slice in unit.slices) for (frame in slice.frames) {
            out.putInt(frame.offset).putInt(frame.length).putInt(frame.type).putInt(frame.id).putInt(frame.blocks)
                .putInt(frame.rate).putInt(frame.acmod).putInt(if (frame.lfe) 1 else 0).putInt(frame.bsid)
                .putInt(if (frame.chanmap != null) 1 else 0).putInt(frame.chanmap ?: 0).putInt(frame.codedRoles.size)
        }
        var first = 0
        unit.slices.forEachIndexed { index, slice ->
            out.putInt(first).putInt(slice.frames.size).putLong(slicePts[index]); first += slice.frames.size
        }
        return out.array()
    }
    fun parseFrame(bytes: ByteArray, offset: Int = 0): dev.usbdac.player.Eac3FrameSyntax.Frame =
        dev.usbdac.player.Eac3FrameSyntax.parseFrame(bytes, offset)
    fun parse(bytes: ByteArray, proof: Eac3EncodedAccessUnitProof): Unit {
        if (!java.security.MessageDigest.isEqual(java.security.MessageDigest.getInstance("SHA-256").digest(bytes), proof.sampleSha256()))
            throw IOException("eac3_sample_identity")
        val config = proof.dec3()
        if (config.size < 5 || ((config[3].toInt() ushr 1) and 7) != proof.channelsMode ||
            (config[3].toInt() and 1 != 0) != proof.lfe || ((config[4].toInt() ushr 1) and 15) != proof.dependentFieldRaw ||
            (if (proof.dependentFieldRaw == 0) 0 else if (config.size >= 6) ((config[4].toInt() and 1) shl 8) or (config[5].toInt() and 255) else -1) != proof.locations)
            throw IOException("eac3_config_mismatch")
        return parseIso(bytes, proof.sampleRate, proof.timeScale.toLong(), proof.duration, config, proof.joc)
    }

    /** File and adaptive ISO paths share the same original-sample presentation plan. */
    fun parseIso(bytes: ByteArray, sampleRate: Int, timeScale: Long, duration: Long, dec3: ByteArray, joc: Boolean): Unit {
        if (bytes.isEmpty() || bytes.size > 221184 || timeScale <= 0 || duration <= 0 || sampleRate <= 0)
            throw IOException("eac3_au_bounds")
        if (BigInteger.valueOf(duration).multiply(BigInteger.valueOf(sampleRate.toLong())) !=
            BigInteger.valueOf(1536).multiply(BigInteger.valueOf(timeScale))) throw IOException("eac3_duration_unqualified")
        if (dec3.size < 5 || (dec3[1].toInt() and 7) != 0) throw IOException("eac3_config_unqualified")
        val frequencyCode = (dec3[2].toInt() and 255) ushr 6
        if (frequencyCode !in 0..2 || intArrayOf(48000, 44100, 32000)[frequencyCode] != sampleRate ||
            dec3[2].toInt() and 1 != 0 || dec3[4].toInt() and 0xe0 != 0) throw IOException("eac3_config_unqualified")
        val channelsMode = (dec3[3].toInt() ushr 1) and 7
        val expectedLfe = dec3[3].toInt() and 1 != 0
        val dependentFieldRaw = (dec3[4].toInt() ushr 1) and 15
        if (dependentFieldRaw > 0 && dec3.size < 6) throw IOException("eac3_config_unqualified")
        val expectedLocations = if (dependentFieldRaw == 0) 0 else ((dec3[4].toInt() and 1) shl 8) or (dec3[5].toInt() and 255)
        val expectedBsid = (dec3[2].toInt() ushr 1) and 31
        val sliceFrames = ArrayList<Int>()
        val slicesPlan = ArrayList<Slice>()
        var slicePlan = ArrayList<dev.usbdac.player.Eac3FrameSyntax.Frame>()
        var lanes = linkedMapOf<Role, Lane>()
        var offset = 0; var blocks = 0; var slices = 0; var dependencies = -1; var dep = 0
        var sliceBlocks = 0; var locations = 0; var sliceLocations = 0
        var sliceRoles = emptySet<Role>(); var topology: Set<Role>? = null
        fun closeSlice() {
            if (sliceBlocks == 0) return
            slicesPlan.add(Slice(slicePlan.toList(), lanes.values.toList()))
            if (dependencies < 0) { dependencies = dep; locations = sliceLocations; topology = sliceRoles }
            else if (dependencies != dep || locations != sliceLocations || topology != sliceRoles) throw IOException("eac3_topology_changed")
        }
        while (offset < bytes.size) {
            val frame = parseFrame(bytes, offset)
            val size = frame.length; val type = frame.type; val id = frame.id; val frameBlocks = frame.blocks
            val mode = frame.acmod; val lfe = frame.lfe; val bsid = frame.bsid; val chanmap = frame.chanmap
            val codedRoles = frame.codedRoles
            if (frame.rate != sampleRate) throw IOException("eac3_geometry")
            when (type) {
                0 -> {
                    closeSlice(); if (id != 0 || bsid != expectedBsid || mode != channelsMode || lfe != expectedLfe || ++slices > 6) throw IOException("eac3_independent_unqualified")
                    blocks += frameBlocks; if (blocks > 6) throw IOException("eac3_au_bounds")
                    slicePlan = arrayListOf(frame)
                    lanes = linkedMapOf()
                    codedRoles.forEachIndexed { index, role -> lanes[role] = Lane(role, offset, 0, index, null) }
                    sliceBlocks = frameBlocks; sliceFrames.add(frameBlocks * 256); dep = 0; sliceLocations = 0
                    sliceRoles = codedRoles.toSet()
                }
                1 -> {
                    if (sliceBlocks == 0 || id != dep || dep >= 8 || frameBlocks != sliceBlocks) throw IOException("eac3_dependent_association")
                    dep++
                    slicePlan.add(frame)
                    codedRoles.forEachIndexed { index, role ->
                        val previous = lanes[role]
                        if (previous != null && previous.bank != 0) throw IOException("eac3_conflicting_dependent_role")
                        lanes[role] = Lane(role, offset, id + 1, index, previous?.frameOffset)
                    }
                    if (chanmap != null) {
                        for (index in 0..15) if (chanmap and (1 shl (15-index)) != 0) {
                            if (index in 5..12) sliceLocations = sliceLocations or (1 shl (index-5))
                            if (index == 14) sliceLocations = sliceLocations or 256
                        }
                    }
                    sliceRoles = sliceRoles + codedRoles
                }
                else -> throw IOException("eac3_stream_type_unqualified")
            }
            offset += size
        }
        closeSlice()
        if (blocks != 6 || dependencies !in 0..8 || topology == null || topology!!.size > 16) throw IOException("eac3_au_bounds")
        val raw = dependentFieldRaw
        val countCoded = raw == dependencies
        val finalId = dependencies > 0 && raw == dependencies - 1
        if ((!countCoded && !finalId) || (countCoded && finalId) || locations != expectedLocations) throw IOException("eac3_dec3_dependent_convention_unqualified")
        return Unit(bytes.copyOf(), sampleRate, topology!!, blocks, dependencies, sliceFrames.toList(), if (countCoded) "count" else "final_id", joc, slicesPlan.toList())
    }
}
