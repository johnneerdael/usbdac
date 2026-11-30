package dev.usbdac

import dev.usbdac.internal.Native
import org.junit.Assume.assumeTrue
import org.junit.BeforeClass
import org.junit.Test
import org.junit.Assert.assertTrue

class PcmLayoutHostJniTest {
    companion object {
        @BeforeClass @JvmStatic fun loadHostJni() {
            val path = System.getenv("USBDAC_TEST_HOST_JNI")
            assumeTrue("host JNI gate requires USBDAC_TEST_HOST_JNI", !path.isNullOrBlank())
            System.load(checkNotNull(path))
        }
    }
    @Test fun invalidOwnersAndMalformedRequestsReturnNativeErrors() {
        val request = """{"sample_rate":48000,"channels":2,"bit_depth":16,"encoding":"pcm","rate_policy":"exact"}"""
        val layout = """{"version":1,"policy":"permutation","positions":["front_left","front_right"]}"""
        assertTrue(runCatching { nativeCall { Native.dacNegotiatePcmLayout(0, request, layout) } }.exceptionOrNull() is DacException)
        assertTrue(runCatching { nativeCall { Native.dacNegotiatePcmLayout(0, request, "{}") } }.exceptionOrNull() is DacException)
        assertTrue(runCatching { nativeCall { Native.streamOpenPcmLayout(0, -1, Any()) } }.exceptionOrNull() is DacException)
        assertTrue(runCatching { nativeCall { Native.streamOpenPcmLayout(-1, 0, Any()) } }.exceptionOrNull() is DacException)
        assertTrue(runCatching { nativeCall { Native.streamOpen(0, 0, Any()) } }.exceptionOrNull() is DacException)
    }
}
