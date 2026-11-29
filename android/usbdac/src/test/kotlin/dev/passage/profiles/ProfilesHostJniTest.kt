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

    @Test
    fun equalizerApoImportAndHandOverRunThroughJni() {
        val stage = Native.profilesImportEqualizerApo(
            "Preamp: -6.2 dB\nFilter 1: ON LSC Fc 105 Hz Gain 5.3 dB Q 0.70\nFilter 2: OFF PK Fc 240 Hz Gain -2.1 dB Q 1.41\n",
            "Imported",
        )
        assertTrue(stage, stage.contains("\"type\":\"parametricEq\""))
        assertTrue(stage, stage.contains("\"enabled\":false"))
        val refused = runCatching { Native.profilesImportEqualizerApo("GraphicEQ: 20 0; 20000 0", null) }
        assertTrue(refused.exceptionOrNull()?.message.orEmpty().contains("GraphicEQ"))

        val format = """{"sampleRate":48000,"channels":2,"validBits":24,"subslotBytes":3,"encoding":"pcm"}"""
        val first = """{"schema":"usbdac.profiles/v1","enabled":true,"stages":[$stage]}"""
        val handle = Native.profilesProcessorCreate(format, first)
        val next = Native.profilesProcessorCreate(format, first)
        try {
            Native.profilesProcessorCrossfade(handle, next, -1)
            assertTrue(Native.profilesProcessorStats(handle).contains("\"crossfading\":true"))
            assertTrue(runCatching { Native.profilesProcessorCrossfade(handle, handle, -1) }.isFailure)
            val buffer = ByteBuffer.allocateDirect(48_000 * 6 / 10) // 100 ms
            buffer.put(ByteArray(buffer.capacity()))
            buffer.flip()
            Native.profilesProcessorProcess(handle, buffer, 0, buffer.capacity())
            assertTrue(Native.profilesProcessorStats(handle).contains("\"crossfading\":false"))
            // The hand-over consumed the second handle.
            assertTrue(runCatching { Native.profilesProcessorStats(next) }.isFailure)
        } finally {
            Native.profilesProcessorClose(handle)
        }
    }
}
