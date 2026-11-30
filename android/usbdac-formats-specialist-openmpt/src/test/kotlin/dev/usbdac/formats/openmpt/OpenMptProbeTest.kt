package dev.usbdac.formats.openmpt

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import dev.usbdac.formats.essential.NativeBackendProbe
import org.junit.Assert.*
import org.junit.Test

@OptIn(UnstableApi::class)
class OpenMptProbeTest {
    @Test fun arbitraryId3TitleDoesNotSuppressModMarkerInspection() {
        val module = ByteArray(1084)
        "ID3 ordinary title".toByteArray().copyInto(module)
        "M.K.".toByteArray().copyInto(module, 1080)
        val backend = OpenMptBackend()
        assertEquals(NativeBackendProbe.NEED_UP_TO_1084, backend.probe(module.copyOf(12)))
        assertEquals(NativeBackendProbe.CANDIDATE, backend.probe(module))
    }
    @Test fun shortCompetingMagicAloneDoesNotEstablishAnotherFormat() {
        val backend = OpenMptBackend()
        for (title in listOf("wvpk", "fLaC", "RIFF", "caff", "OggS")) {
            val prefix = ByteArray(12); title.toByteArray().copyInto(prefix)
            assertEquals(title, NativeBackendProbe.NEED_UP_TO_1084, backend.probe(prefix))
        }
    }
}
