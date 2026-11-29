package dev.usbdac.player.runtime

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CodingErrorAction

internal data class ConfiguredWireIntent(
    val pcmMode: Int, val pcmFlags: Int, val digitalMode: Int, val confirmation: Int,
    val preservation: Int, val fallbackMask: Int, val iecEnabled: Boolean, val iecCodecMask: Int,
    val iecSelection: Int, val iecSelectionCodecMask: Int, val dsdIntent: Int, val drmRoute: Int,
    val drmBinding: Int, val drmPcmFlags: Int, val drmMimes: List<String>, val hostToken: Long,
)
internal data class PlaybackCommand(val kind: Int, val id: Long, val text: String? = null, val value: Long = 0,
    val sourceKind: Int = 0, val mediaHint: Int = 0, val hostToken: Long = 0, val configured: ConfiguredWireIntent? = null, val controlMode: Int = 0, val controlValue: Double = 0.0)
internal object PlaybackWire {
    fun allowsCreate(kind: Int, minor: Int): Boolean = when (minor) {
        0 -> kind == PlaybackWireIds.CREATE
        1 -> kind == PlaybackWireIds.CREATE_SELECTED
        2 -> kind == PlaybackWireIds.CREATE_STANDARD
        3 -> kind == PlaybackWireIds.CREATE_DSD_STANDARD
        4, 5, 6 -> kind in setOf(PlaybackWireIds.CREATE, PlaybackWireIds.CREATE_SELECTED, PlaybackWireIds.CREATE_STANDARD, PlaybackWireIds.CREATE_DSD_STANDARD) || (minor >= 5 && kind == PlaybackWireIds.CREATE_PLATFORM_DRM) || (minor == 6 && kind == PlaybackWireIds.CREATE_CONFIGURED)
        else -> false
    }
    fun decode(bytes: ByteArray): PlaybackCommand {
        require(bytes.size in 9..PlaybackWireIds.MAX_COMMAND_BYTES)
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        val kind = b.get().toInt() and 255
        val id = b.long
        require(id > 0)
        var text: String? = null
        var value = 0L
        var sourceKind = 0; var mediaHint = 0; var hostToken = 0L
        var configured: ConfiguredWireIntent? = null
        var controlMode = 0; var controlValue = 0.0
        when (kind) {
            PlaybackWireIds.SET_URI -> {
                require(b.remaining() >= 4)
                val n = b.int
                require(n in 1..PlaybackWireIds.MAX_URI_BYTES && n == b.remaining())
                text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(b.slice()).toString()
                b.position(b.limit())
            }
            PlaybackWireIds.SET_TYPED_SOURCE -> {
                require(b.remaining() >= 6)
                sourceKind = b.get().toInt() and 255; mediaHint = b.get().toInt() and 255
                require(sourceKind in 0..3 && mediaHint in 0..4 &&
                    (sourceKind == 3 && mediaHint in setOf(0, 4) || sourceKind != 3 && mediaHint != 4))
                val n = b.int; require(n in 1..PlaybackWireIds.MAX_URI_BYTES && n == b.remaining())
                text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(b.slice()).toString()
                b.position(b.limit())
            }
            PlaybackWireIds.SEEK_MS -> { require(b.remaining() == 8); value = b.long; require(value >= 0) }
            PlaybackWireIds.CREATE -> { require(b.remaining() == 1); value = (b.get().toInt() and 255).toLong(); require(value in 0..1) }
            PlaybackWireIds.CREATE_STANDARD -> { require(b.remaining() == 1); value = (b.get().toInt() and 255).toLong(); require(value in 0..15 && ((value and 1L) != 0L || value == 0L)) }
            PlaybackWireIds.CREATE_DSD_STANDARD -> { require(b.remaining() == 1); value = (b.get().toInt() and 255).toLong(); require(value in 1..127 && (value and 7L) in 1..4 && ((value and 8L) != 0L || (value and 112L) == 0L)) }
            PlaybackWireIds.CREATE_SELECTED -> { require(b.remaining() == 1); value = (b.get().toInt() and 255).toLong(); require(value in 0..7) }
            PlaybackWireIds.CREATE_PLATFORM_DRM -> { require(b.remaining() == 9); value = (b.get().toInt() and 255).toLong(); require(value in 0..63 && (value and 1L != 0L || value == 0L)); hostToken = b.long; require(hostToken >= 0) }
            PlaybackWireIds.CREATE_CONFIGURED -> {
                require(b.remaining() >= 29)
                fun u8() = b.get().toInt() and 255
                val pcm = u8(); val flags = u8(); val digital = u8(); val confirmation = u8()
                val preservation = u8(); val fallback = u8(); val enabled = u8(); val codecs = b.int
                val selection = u8(); val selectionCodecs = b.int
                val dsd = u8(); val route = u8(); val binding = u8(); val drmFlags = u8(); val count = u8()
                require(pcm in 0..3 && flags in 0..7 && when (pcm) { 0 -> flags == 0; 1, 3 -> true; else -> flags in 0..1 })
                require(digital in 0..1 && confirmation in 0..1 && preservation in 0..1 && fallback in 0..15)
                require(digital != 0 || (preservation == 0 && fallback == 0 && (pcm == 2 || confirmation == 0)))
                require(preservation != 0 || (fallback and 7) == 0)
                require(enabled in 0..1 && codecs in 0..3 && ((enabled == 1) == (codecs != 0)))
                require(selection in 0..3 && selectionCodecs in 0..3 && (selectionCodecs and codecs) == selectionCodecs)
                require((selection == 0 && selectionCodecs == 0) || (selection != 0 && selectionCodecs != 0))
                require(dsd in 0..4 && route in 0..3 && binding in 0..1 && drmFlags in 0..15 && count in 0..32)
                require(route !in setOf(0, 3) || (drmFlags == 0 && count == 0))
                val mimes = ArrayList<String>(count)
                repeat(count) {
                    require(b.remaining() >= 10)
                    val n = b.short.toInt() and 65535; require(n in 1..128 && b.remaining() >= n + 8)
                    val raw = ByteArray(n); b.get(raw)
                    require(raw.all { (it.toInt() and 255).let { c -> c in 97..122 || c in 48..57 || c in listOf(47, 46, 95, 43, 45) } })
                    val mime = raw.toString(Charsets.US_ASCII); require(mime.startsWith("audio/") && (mimes.isEmpty() || mimes.last() < mime)); mimes.add(mime)
                }
                hostToken = b.long; require(hostToken > 0)
                configured = ConfiguredWireIntent(pcm, flags, digital, confirmation, preservation, fallback, enabled == 1,
                    codecs, selection, selectionCodecs, dsd, route, binding, drmFlags, mimes, hostToken)
            }
            PlaybackWireIds.SET_PLAYER_GAIN -> {
                require(b.remaining() == 12); value = b.long; require(value > 0)
                controlValue = b.float.toDouble(); require(controlValue.isFinite() && controlValue in 0.0..1.0)
            }
            PlaybackWireIds.SET_PLAYER_MUTE, PlaybackWireIds.SET_DEVICE_MUTE -> {
                require(b.remaining() == 9); value = b.long; require(value > 0)
                controlMode = b.get().toInt() and 255; require(controlMode in 0..1)
            }
            PlaybackWireIds.SET_DEVICE_LEVEL -> {
                require(b.remaining() == 17); value = b.long; require(value > 0)
                controlMode = b.get().toInt() and 255; require(controlMode in 0..1)
                controlValue = b.double; require(controlValue.isFinite() && (controlMode != 0 || controlValue in 0.0..1.0))
            }
            PlaybackWireIds.REVOKE_CUSTOM_IEC -> { require(b.remaining() == 8); value = b.long; require(value > 0) }
            PlaybackWireIds.PREPARE, PlaybackWireIds.PLAY,
            PlaybackWireIds.PAUSE, PlaybackWireIds.STOP -> Unit
            else -> error("Unknown command")
        }
        require(!b.hasRemaining())
        return PlaybackCommand(kind, id, text, value, sourceKind, mediaHint, hostToken, configured, controlMode, controlValue)
    }
    fun event(kind: Int, sequence: Long, vararg values: Long): ByteArray =
        ByteBuffer.allocate(9 + values.size * 8).order(ByteOrder.BIG_ENDIAN).put(kind.toByte())
            .putLong(sequence).apply { values.forEach { putLong(it) } }.array()
    fun selected(sequence: Long, json: String): ByteArray {
        val value = org.json.JSONObject(json)
        val bytes = java.io.ByteArrayOutputStream()
        val out = java.io.DataOutputStream(bytes)
        fun text(text: String?) {
            if (text == null) { out.writeShort(65535); return }
            val encoded = text.toByteArray(Charsets.UTF_8)
            require(encoded.size <= 4096); out.writeShort(encoded.size); out.write(encoded)
        }
        fun tuple(key: String) {
            val tuple = value.getJSONObject(key)
            out.writeInt(tuple.getInt("rate")); out.writeByte(tuple.getInt("channels"))
            out.writeByte(tuple.getInt("bits")); out.writeByte(tuple.getInt("slot"))
            out.writeInt(tuple.getInt("counter_rate")); text(tuple.getString("encoding"))
        }
        fun strings(key: String, maximum: Int) {
            val array = value.getJSONArray(key); require(array.length() <= maximum); out.writeByte(array.length())
            for (i in 0 until array.length()) text(array.getString(i))
        }
        out.writeByte(PlaybackWireIds.SELECTED); out.writeLong(sequence)
        out.writeByte(when (value.getString("provenance")) { "native_session" -> 1; "software_transport" -> 2; else -> error("provenance") })
        text(value.getString("kind")); tuple("requested"); tuple("wire")
        text(if (value.isNull("conversion")) null else value.getString("conversion"))
        text(value.getString("reason")); text(value.getString("guarantee"))
        text(if (value.isNull("route")) null else value.getString("route"))
        strings("rejections", 32); strings("source_channels", 8); strings("producer_channels", 8); strings("wire_channels", 8)
        val mapping = value.getJSONArray("wire_to_input"); require(mapping.length() <= 8); out.writeByte(mapping.length())
        for (i in 0 until mapping.length()) out.writeByte(mapping.getInt(i))
        out.writeByte(when (value.getString("retirement")) { "active" -> 1; "unresolved" -> 2; else -> error("retirement") })
        val result = bytes.toByteArray(); require(result.size <= 8192); return result
    }
    fun dsdEvidence(sequence: Long, json: String, kind: Int = PlaybackWireIds.DSD_EVIDENCE): ByteArray {
        val payload = json.toByteArray(Charsets.UTF_8); require(payload.size in 1..8192)
        return ByteBuffer.allocate(13 + payload.size).order(ByteOrder.BIG_ENDIAN)
            .put(kind.toByte()).putLong(sequence).putInt(payload.size).put(payload).array()
    }
    fun controlResult(sequence: Long, commandId: Long, revision: Long, control: Int, result: Int): ByteArray =
        ByteBuffer.allocate(27).order(ByteOrder.BIG_ENDIAN).put(PlaybackWireIds.CONTROL_RESULT.toByte()).putLong(sequence)
            .putLong(commandId).putLong(revision).put(control.toByte()).put(result.toByte()).array()
    fun receipt(sequence: Long, outcome: Int): ByteArray =
        ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN).putLong(sequence).putInt(outcome).array()
}
