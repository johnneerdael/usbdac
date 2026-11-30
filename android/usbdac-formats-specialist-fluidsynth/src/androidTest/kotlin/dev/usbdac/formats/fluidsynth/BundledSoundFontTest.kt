package dev.usbdac.formats.fluidsynth
import androidx.test.ext.junit.runners.AndroidJUnit4
import android.content.res.AssetFileDescriptor
import android.os.ParcelFileDescriptor
import org.junit.Assert.fail
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
@RunWith(AndroidJUnit4::class)
class BundledSoundFontTest {
    @Test fun installedAssetUsesAuthenticatedNonzeroSubrange() {
        val lease = BundledSoundFont.open(InstrumentationRegistry.getInstrumentation().targetContext)
        try {
            lease.verify { false }
            assertTrue(lease.base > 0)
            assertEquals(BundledSoundFont.LENGTH, lease.length)
            assertTrue(lease.identity[2] >= lease.base + lease.length)
            // Geometry, bounded seek, atomic failure/cancel, TLS scope and path denial.
            assertEquals(511, FluidSynthProbe.probe(lease.fd, lease.base, lease.length))
            assertEquals(1, FluidSynthProbe.canary(lease.fd, lease.base, lease.length))
            assertEquals(3, FluidSynthStockProbe.canary(lease.fd, lease.base, lease.length))
            assertTrue(lease.identity[2] > lease.base + lease.length)
            val wrongDescriptor = AssetFileDescriptor(ParcelFileDescriptor.dup(lease.descriptor.fileDescriptor), lease.base + 1, lease.length)
            val constructor = BundledSoundFont::class.java.getDeclaredConstructor(AssetFileDescriptor::class.java, java.lang.Long.TYPE).apply { isAccessible = true }
            val wrong = constructor.newInstance(wrongDescriptor, lease.generation + 1)
            try {
                try { wrong.verify { false }; fail("Wrong subrange digest was accepted") }
                catch (expected: FluidSynthFailure.Asset) { /* expected digest refusal */ }
            } finally { wrong.close() }
        } finally { lease.close() }
    }
}
