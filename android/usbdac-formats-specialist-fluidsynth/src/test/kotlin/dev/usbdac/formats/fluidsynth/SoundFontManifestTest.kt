package dev.usbdac.formats.fluidsynth
import org.junit.Assert.assertEquals
import org.junit.Test
class SoundFontManifestTest {
    @Test fun pinnedIdentity() {
        assertEquals(215614036L, BundledSoundFont.LENGTH)
        assertEquals("ee51d2c4b1525e70f19a45909c4fd7a2e26d91d115fa89dbf5a6bc413d8b9bf3", FluidSynthDescriptor().assetSha256)
    }
}
