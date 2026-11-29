package dev.usbdac.formats.archive

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import dev.usbdac.media3.NativePcmObservationChannel
import dev.usbdac.sourceio.OwnedLocalInputLease
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/** Explicit debug-only fault in the already-associated correction owner. */
@OptIn(UnstableApi::class)
object WavPackFaultProbe {
    private val allowed = mapOf(
        "5cd744c19883fd5804b9ef2967bedf079d8e756f4822d8235ccc52bcbc98533e" to 9552L,
        "9381f2700d1936b726131c6bae7bddd8265fd4688d044d42c71359aee82f39dd" to 10124L,
        "1308a1a8e652e95a5e1422e5ebcdb1777e6fc728547a9cec0c30b4d61c665593" to 10440L,
        "e3c9c5eb306158fdca42a035d8f43ed8f2baf390316d0d3a635ec6beeba3f832" to 7510L,
    )
    fun create(observation: NativePcmObservationChannel?, resolver: WavPackCompanionResolver,
        associationId: String, correctionSha256: ByteArray, offset: Long): ArchiveFormats {
        require(associationId.isNotBlank() && associationId.length <= 128 && correctionSha256.size == 32)
        val hash = correctionSha256.joinToString("") { "%02x".format(it.toInt() and 255) }
        require(allowed[hash] == offset)
        val expected = correctionSha256.copyOf()
        val factory = WavPackDebugFaultFactory { actualId, actualHash, owner ->
            if (actualId != associationId) null
            else {
                require(MessageDigest.isEqual(expected, actualHash) && offset < owner.grantedLength())
                Fault(owner, offset)
            }
        }
        return ArchiveFormats.withDebugFault(observation, resolver, factory)
    }

    private class Fault(private val delegate: OwnedLocalInputLease, private val offset: Long) : WavPackCorrectionProbe {
        private val armed = AtomicBoolean(false)
        override val input: OwnedLocalInputLease = object : OwnedLocalInputLease by delegate {
            override fun readAt(relative: Long, buffer: ByteArray, offsetInBuffer: Int, count: Int): Int {
                if (armed.get() && count > 0 && relative <= offset && count.toLong() > offset - relative)
                    throw IOException("Injected correction read failure")
                return delegate.readAt(relative, buffer, offsetInBuffer, count)
            }
        }
        override fun arm() { armed.set(true) }
    }
}
