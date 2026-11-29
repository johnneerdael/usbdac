package dev.passage.profiles

import dev.usbdac.BitPerfectState
import dev.usbdac.Guarantee
import dev.usbdac.OutputDecision
import dev.usbdac.OutputKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SignalPathTest {
    private val decision = OutputDecision(
        kind = OutputKind.DIRECT_USB,
        guarantee = Guarantee.VERIFIED_BY_LIBRARY,
        reason = "direct",
        route = null,
        dac = null,
        conversion = null,
        needsUsbPermission = null,
        alternativesRejected = emptyList(),
    )
    private val stage = ProfileStageInfo(
        kind = "headphone_correction",
        profileId = "oratory1990/over-ear/Sennheiser HD 650",
        name = "Sennheiser HD 650",
        label = "Headphone correction · Sennheiser HD 650",
        customized = false,
    )

    @Test
    fun losslessWithNoTransformsIsBitPerfect() {
        val path = PassageProfiles.describeSignalPath(
            decision,
            BitPerfectState.Verified,
            emptyList(),
            SourceFidelity.LOSSLESS,
            "FLAC 24/96",
        )
        assertEquals(FidelityVerdict.BIT_PERFECT, path.verdict)
        assertEquals("Bit-perfect", path.headline)
    }

    @Test
    fun aProfileIsPersonalizedNotABitPerfectFailure() {
        val path = PassageProfiles.describeSignalPath(
            decision,
            BitPerfectState.Verified,
            listOf(stage),
            SourceFidelity.LOSSLESS,
            "FLAC 16/44.1",
        )
        assertEquals(FidelityVerdict.PERSONALIZED, path.verdict)
        assertEquals("Personalized · Sennheiser HD 650", path.headline)
        assertTrue(path.detail.contains("Source unchanged"))
    }

    @Test
    fun aLossySourceIsLabelledEvenWhenTheTransportIsVerified() {
        val path = PassageProfiles.describeSignalPath(
            decision,
            BitPerfectState.Verified,
            emptyList(),
            SourceFidelity.LOSSY,
            "AAC 256",
        )
        assertEquals(FidelityVerdict.SOURCE_LOSSY, path.verdict)
        assertEquals("Direct USB · AAC 256", path.headline)
    }

    @Test
    fun anUnknownSourceCannotClaimBitPerfect() {
        val path = PassageProfiles.describeSignalPath(
            decision,
            BitPerfectState.Verified,
            emptyList(),
            SourceFidelity.UNKNOWN,
        )
        assertEquals(FidelityVerdict.SOURCE_UNKNOWN, path.verdict)
    }

    @Test
    fun anUnverifiedTransportOverridesEverything() {
        val path = PassageProfiles.describeSignalPath(
            decision,
            BitPerfectState.NotVerified(null, "feedback lost"),
            listOf(stage),
            SourceFidelity.LOSSLESS,
        )
        assertEquals(FidelityVerdict.NOT_VERIFIED, path.verdict)
        assertEquals("feedback lost", path.headline)
        assertTrue(path.detail.contains("Sennheiser HD 650"))
    }

    @Test
    fun softwareGainIsNotSilent() {
        val path = PassageProfiles.describeSignalPath(
            decision,
            BitPerfectState.Verified,
            emptyList(),
            SourceFidelity.LOSSLESS,
            softwareGainDb = -3f,
        )
        assertEquals(FidelityVerdict.SOFTWARE_GAIN, path.verdict)
        assertTrue(path.headline.contains("-3.0 dB"))
    }
}
