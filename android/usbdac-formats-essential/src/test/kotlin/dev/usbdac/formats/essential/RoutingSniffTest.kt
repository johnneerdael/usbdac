package dev.usbdac.formats.essential

import org.junit.Assert.*
import org.junit.Test

class RoutingSniffTest {
    @Test fun detectsFlacFromBytesWithoutFileNameOrMime() {
        val bytes = checkNotNull(javaClass.getResourceAsStream("/flac32.flac")).use { it.readNBytes(42) }
        assertTrue(ContainerAdmission.flac(bytes) is ContainerAdmission.Decision.Native)
        bytes[0] = 0
        assertTrue(ContainerAdmission.flac(bytes) is ContainerAdmission.Decision.Stock)
    }
    @Test fun truncatedAndMalformedHeadersAreNotRecognized() {
        assertTrue(ContainerAdmission.flac(ByteArray(41)) is ContainerAdmission.Decision.Stock)
        val bytes = checkNotNull(javaClass.getResourceAsStream("/flac32.flac")).use { it.readNBytes(42) }
        bytes[7] = 33
        assertTrue(ContainerAdmission.flac(bytes) is ContainerAdmission.Decision.Corrupt)
    }
}
