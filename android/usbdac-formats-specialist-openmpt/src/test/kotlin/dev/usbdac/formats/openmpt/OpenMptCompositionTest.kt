package dev.usbdac.formats.openmpt

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import org.junit.Assert.*
import org.junit.Test

@OptIn(UnstableApi::class)
class OpenMptCompositionTest {
    @Test fun discoveryAndTwoPlayerBindingsDoNotLoadTheNativeEngine() {
        val spec = OpenMptFormats()
        val first = spec.bindForPlayer(); val second = spec.bindForPlayer()
        assertNotSame(first, second); assertNotSame(first.extension, second.extension)
        assertTrue(OpenMptBackend().recognizes("IMPM".toByteArray()))
        first.close(); second.close()
    }
}
