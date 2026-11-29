package dev.passage.profiles

import dev.usbdac.internal.Native
import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.BeforeClass
import org.junit.Test

/**
 * Runs the production JNI bridge against the host `libusbdac.dylib`/`.so`.
 * Gated on `USBDAC_TEST_HOST_JNI`, like the other host-JNI tests.
 */
class ProfilesHostJniTest {
    companion object {
        @BeforeClass
        @JvmStatic
        fun loadHostJni() {
            val path = System.getenv("USBDAC_TEST_HOST_JNI")
            assumeTrue("host JNI gate requires USBDAC_TEST_HOST_JNI", !path.isNullOrBlank())
            System.load(checkNotNull(path))
        }
    }

    @Test
    fun catalogueAndProcessorRoundTripThroughJni() {
        assertTrue(Native.profilesCatalogVersion().startsWith("autoeq-"))
        assertEquals(6_033, Native.profilesCatalogCount())
        assertTrue(Native.profilesSearch("hd650", 5).contains("Sennheiser HD 650"))
        assertTrue(Native.profilesCorrection("oratory1990/over-ear/Sennheiser HD 650") != null)

        val profile = """
            {
              "schema": "usbdac.profiles/v1",
              "enabled": true,
              "stages": [{
                "type": "headphoneCorrection",
                "profile": "oratory1990/over-ear/Sennheiser HD 650",
                "bassBoostDb": 3.0,
                "maxGainDb": 6.0
              }]
            }
        """.trimIndent()
        val format = """{"sampleRate":48000,"channels":2,"validBits":16,"subslotBytes":2,"encoding":"pcm"}"""
        val handle = Native.profilesProcessorCreate(format, profile)
        try {
            val buffer = ByteBuffer.allocateDirect(16)
            buffer.put(ByteArray(16))
            buffer.flip()
            assertEquals(16, Native.profilesProcessorProcess(handle, buffer, 0, 16))
            val stats = Native.profilesProcessorStats(handle)
            assertTrue(stats.contains("\"customized\":true"))
            assertTrue(stats.contains("\"peakGainDb\""))
            assertTrue(Native.profilesProcessorCurve(handle, 16).contains("\"frequencies\""))
            Native.profilesProcessorReset(handle)
            assertTrue(stats.contains("\"clippedSamples\":0"))
        } finally {
            Native.profilesProcessorClose(handle)
        }
    }
}
