package dev.usbdac.formats.essential

import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class ProgressiveRequestPolicyTest {
    private val original = mapOf("Icy-MetaData" to "1")
    @Test fun pinnedProgressiveHeadersAndMatchingStrongEtagAreAccepted() {
        ProgressiveRequestPolicy.validateHeaders(original, mapOf("icy-metadata" to "1"), null)
        ProgressiveRequestPolicy.validateHeaders(original, mapOf("Icy-MetaData" to "1", "If-Range" to "\"abc\""), "\"abc\"")
        assertEquals("\"abc\"", ProgressiveRequestPolicy.strongEtag(mapOf("eTaG" to listOf("\"abc\""))))
    }
    @Test fun changedHeadersWeakOrMismatchedEtagsAreRejected() {
        val invalid = listOf(
            mapOf("Icy-MetaData" to "0"),
            mapOf("Icy-MetaData" to "1", "Authorization" to "changed"),
            mapOf("Icy-MetaData" to "1", "If-Range" to "\"different\""),
            mapOf("Icy-MetaData" to "1", "If-Range" to "W/\"abc\"")
        )
        for (headers in invalid) try {
            ProgressiveRequestPolicy.validateHeaders(original, headers, "\"abc\""); fail("accepted $headers")
        } catch (_: IOException) { }
        assertNull(ProgressiveRequestPolicy.strongEtag(mapOf("ETag" to listOf("W/\"abc\""))))
    }
    @Test fun interleavedIcyMetadataCannotBeNativeCandidate() {
        assertTrue(ProgressiveRequestPolicy.hasIcyMetadata(mapOf("iCy-MeTaInT" to listOf("16000"))))
        assertFalse(ProgressiveRequestPolicy.hasIcyMetadata(mapOf("Content-Type" to listOf("audio/flac"))))
    }
}
