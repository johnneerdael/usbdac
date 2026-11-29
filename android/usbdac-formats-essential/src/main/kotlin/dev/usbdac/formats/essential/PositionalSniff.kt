package dev.usbdac.formats.essential

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Keep initial positional sniff inside the mandatory container metadata prefix. */
internal object PositionalSniff {
    fun target(localPositional: Boolean, bytes: ByteArray, count: Int): Int =
        if (!localPositional || (count >= 4 && String(bytes, 0, 4, Charsets.US_ASCII) == "fLaC")) 42 else 12

    fun metadataOnly(prefix: ByteArray, caf: Boolean): Boolean {
        if (prefix.size != 12) return false
        if (caf) return String(prefix, 8, 4, Charsets.US_ASCII) == "desc"
        val size = ByteBuffer.wrap(prefix, 0, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xffffffffL
        return size == 1L || size >= 16
    }
}
