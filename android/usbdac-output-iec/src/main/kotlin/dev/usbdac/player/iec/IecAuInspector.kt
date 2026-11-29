/*
 * Derived in part from FFmpeg libavcodec/ac3_parser.c, Copyright (c) 2003 Fabrice Bellard and
 * Copyright (c) 2003 Michael Niedermayer, LGPL-2.1-or-later. Exact source and receipt are in
 * assets/notices/ffmpeg9-ac3_parser.c and .json. The checked reader does not establish CRC integrity.
 */
package dev.usbdac.player.iec

import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableBitArray
import androidx.media3.extractor.Ac3Util
import dev.usbdac.player.IecCodec
import java.security.MessageDigest

internal class IecInspectionException(val reason: String) : Exception(reason)
internal class SourceOccurrence(val binding: dev.usbdac.player.IecOccurrenceBinding, val trackKey: String, val formatRevision: Long) {
    val admission get()=binding.admission
    val opaqueToken: String = java.util.UUID.randomUUID().toString()
    val nativeTrackToken: String = java.util.UUID.randomUUID().toString()
}
internal class QualifiedAu internal constructor(val codec: IecCodec, private val payload: ByteArray,
    val sha256: String, val sourcePtsUs: Long, val sampleIndex: Long, val occurrence: SourceOccurrence, val generation: Long) {
    val byteCount: Int get() = payload.size
    fun copyPayload(): ByteArray = payload.copyOf()
    fun sourceFacts() = dev.usbdac.player.IecSourceFacts(codec,generation,sha256,occurrence.opaqueToken,occurrence.admission,occurrence.binding,
        occurrence.binding.outerPeriodUid,occurrence.binding.windowSequence,occurrence.trackKey,occurrence.formatRevision,sourcePtsUs,sampleIndex)
}

/** One complete extractor sample only. No scanning, repair, decryption, or implicit base inference. */
internal object IecAuInspector {
    fun inspect(bytes: ByteArray, codec: IecCodec, ptsUs: Long, sampleIndex: Long,
        occurrence: SourceOccurrence, generation: Long): QualifiedAu {
        if (bytes.size !in 8..24568 || bytes.size % 2 != 0 || ptsUs < 0 || sampleIndex < 0 ||
            occurrence.admission.contentId.isBlank() || occurrence.admission.contentId.length>256 || occurrence.admission.windowSequence < 0 || occurrence.trackKey.isBlank() || occurrence.trackKey.length > 128)
            throw IecInspectionException("invalid_complete_au")
        if ((bytes[0].toInt() and 255) != 0x0b || (bytes[1].toInt() and 255) != 0x77)
            throw IecInspectionException("syncword")
        val info = try { Ac3Util.parseAc3SyncframeInfo(ParsableBitArray(bytes)) }
            catch (_: RuntimeException) { throw IecInspectionException("malformed_header") }
        val expectedMime = if (codec == IecCodec.AC3) MimeTypes.AUDIO_AC3 else MimeTypes.AUDIO_E_AC3
        if (info.mimeType != expectedMime || info.frameSize != bytes.size || info.sampleRate != 48000 || info.sampleCount != 1536)
            throw IecInspectionException("unqualified_codec_frame_or_rate")
        if (codec == IecCodec.AC3) {
            val bsid = (bytes[5].toInt() and 255) ushr 3
            if (bsid > 8) throw IecInspectionException("ac3_shifted_rate_unqualified")
        } else checkEac3Base(bytes)
        val owned = bytes.copyOf()
        val hash = MessageDigest.getInstance("SHA-256").digest(owned).joinToString("") { "%02x".format(it.toInt() and 255) }
        return QualifiedAu(codec, owned, hash, ptsUs, sampleIndex, occurrence, generation)
    }
    private class Bits(private val data: ByteArray) {
        private var position = 0
        fun read(n: Int): Int {
            if (n !in 0..16 || position > data.size * 8 || n > data.size * 8 - position) throw IecInspectionException("truncated_bsi")
            var value = 0
            repeat(n) { value = (value shl 1) or ((data[position / 8].toInt() ushr (7 - position % 8)) and 1); position++ }
            return value
        }
        fun skip(n: Int) { repeat(n) { read(1) } }
    }
    private fun checkEac3Base(bytes: ByteArray) {
        val b=Bits(bytes)
        if (b.read(16)!=0x0b77) throw IecInspectionException("syncword")
        val streamType=b.read(2); val substream=b.read(3); val frameSize=(b.read(11)+1)*2
        val fscod=b.read(2); val blocksCode=b.read(2); val mode=b.read(3); val lfe=b.read(1); val bsid=b.read(5)
        if (streamType!=0 || substream!=0 || frameSize!=bytes.size || fscod!=0 || blocksCode!=3 || bsid !in 11..16)
            throw IecInspectionException("eac3_profile_unqualified")
        val programs=if (mode==0) 2 else 1
        repeat(programs) { b.skip(5); if (b.read(1)!=0) b.skip(8) }
        if (b.read(1)!=0) { // mixing metadata
            if (mode>2) { b.skip(2); if ((mode and 1)!=0) b.skip(6); if ((mode and 4)!=0) b.skip(6) }
            if (lfe!=0 && b.read(1)!=0) b.skip(5)
            repeat(programs) { if (b.read(1)!=0) b.skip(6) }
            if (b.read(1)!=0) b.skip(6)
            when (b.read(2)) { 1 -> b.skip(5); 2 -> b.skip(12); 3 -> { val n=(b.read(5)+2)*8; b.skip(n) } }
            if (mode<2) repeat(programs) { if (b.read(1)!=0) b.skip(14) }
            if (b.read(1)!=0) repeat(6) { if (b.read(1)!=0) b.skip(5) }
        }
        if (b.read(1)!=0) { // informational metadata
            b.skip(3+2)
            if (mode==2) b.skip(4)
            if (mode>=6) b.skip(2)
            repeat(programs) { if (b.read(1)!=0) b.skip(8) }
            b.skip(1) // fscod is known non-reduced
        }
        // Independent six-block stream has neither converter-sync nor converted-AC3 fields.
        if (b.read(1)!=0) throw IecInspectionException("eac3_addbsi_unqualified")
    }
}
