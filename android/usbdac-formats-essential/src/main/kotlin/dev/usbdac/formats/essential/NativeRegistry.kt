package dev.usbdac.formats.essential

/** Build-present codecs are distinct from profiles qualified by end-to-end evidence. */
internal enum class NativeCodec(val wireId: Int, val sourceMime: String, val label: String) {
    FLAC(1, "audio/flac", "FLAC"), ALAC(2, "audio/alac", "ALAC"), WAVPACK(3, "audio/wavpack", "WavPack");
    companion object { fun fromWire(id: Int): NativeCodec = entries.firstOrNull { it.wireId == id } ?: throw NativeFormatException("Unknown native codec") }
}
internal enum class NativeContainer(val wireId: Int) {
    FLAC(1), MOV(2), CAF(3), WAVPACK(4);
    companion object { fun fromWire(id: Int): NativeContainer = entries.firstOrNull { it.wireId == id } ?: throw NativeFormatException("Unknown native container") }
}
internal data class CafTrim(val packetCount: Long, val validFrames: Long, val remainder: Int, val framesPerPacket: Int)
internal data class NativeCandidate(val container: NativeContainer, val codec: NativeCodec, val cafTrim: CafTrim? = null, val flacMask: Int? = null)
internal object NativeRegistry {
    fun accepts(codec: NativeCodec, bits: Int, channels: Int): Boolean = channels in 1..2 && when (codec) {
        NativeCodec.FLAC -> bits in setOf(8, 12, 16, 20, 24, 32)
        NativeCodec.ALAC -> bits in setOf(16, 20, 24, 32)
        NativeCodec.WAVPACK -> bits in setOf(16, 24, 32)
    }
}
