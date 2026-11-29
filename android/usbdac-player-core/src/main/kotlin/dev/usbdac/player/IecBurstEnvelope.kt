package dev.usbdac.player

import java.nio.ByteBuffer
import java.security.MessageDigest

/** Bounded carrier attribution to an admitted AU; no codec interpretation beyond Pc/Pd. */
internal object IecBurstEnvelope {
    fun copyAndCheck(buffer: ByteBuffer, codec: IecCodec, admittedDigest: String): ByteArray {
        val expectedSize=if(codec==IecCodec.AC3) 6144 else 24576
        check(buffer.remaining()==expectedSize)
        val bytes=ByteArray(expectedSize); buffer.duplicate().get(bytes)
        fun word(i:Int)=(bytes[i].toInt() and 255) or ((bytes[i+1].toInt() and 255) shl 8)
        check(word(0)==0xf872 && word(2)==0x4e1f)
        val pd=word(6); val length=if(codec==IecCodec.AC3) { check(pd%8==0); pd/8 } else pd
        check(length in 8..(bytes.size-8) && length%2==0)
        val source=ByteArray(length)
        for(i in source.indices step 2) { source[i]=bytes[8+i+1]; source[i+1]=bytes[8+i] }
        val expectedPc=if(codec==IecCodec.AC3) 1 or ((source[5].toInt() and 7) shl 8) else 0x15
        check(word(4)==expectedPc && bytes.copyOfRange(8+length,bytes.size).all { it==0.toByte() })
        val digest=MessageDigest.getInstance("SHA-256").digest(source).joinToString("") { "%02x".format(it.toInt() and 255) }
        check(digest==admittedDigest)
        return bytes
    }
}
