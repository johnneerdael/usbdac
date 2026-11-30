package dev.usbdac.formats.essential

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertTrue
import org.junit.Test

class AsfHeaderScanTest {
    private fun guid(hex: String) = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private fun obj(id: String, payload: ByteArray = ByteArray(0)) = ByteBuffer.allocate(24 + payload.size).order(ByteOrder.LITTLE_ENDIAN)
        .put(guid(id)).putLong((24 + payload.size).toLong()).put(payload).array()
    private fun file(child: ByteArray) = ByteBuffer.allocate(30 + child.size).order(ByteOrder.LITTLE_ENDIAN)
        .put(guid("3026b2758e66cf11a6d900aa0062ce6c")).putLong((30 + child.size).toLong()).putInt(1).put(1).put(2).put(child).array()
    private fun inspect(bytes: ByteArray) = AsfHeaderScan.inspect(ContainerHeaderCursor(bytes.size.toLong(), { pos, dst, off, count ->
        bytes.copyInto(dst, off, pos.toInt(), pos.toInt() + count); count
    }, {}, { 0L }, 1000))
    @Test fun advancedEncryptionInsideHeaderExtensionIsProtectedBeforeOtherVerdicts() {
        val encryption = obj("338505438169e6499b74ad12cb86d58c")
        val ext = ByteBuffer.allocate(22 + encryption.size).order(ByteOrder.LITTLE_ENDIAN)
            .put(ByteArray(16)).putShort(0).putInt(encryption.size).put(encryption).array()
        assertTrue(inspect(file(obj("b503bf5f2ea9cf118ee300c00c205365", ext))) is AsfHeaderScan.Result.Protected)
        assertTrue(inspect(file(obj("fbb3112223bdd211b4b700a0c955fc6e"))) is AsfHeaderScan.Result.Protected)
    }
}
