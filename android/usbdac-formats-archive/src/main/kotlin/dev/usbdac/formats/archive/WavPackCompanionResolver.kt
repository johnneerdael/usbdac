package dev.usbdac.formats.archive

import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import dev.usbdac.sourceio.LocalResourceReceipt

/** Host-selected correction association; no filename guessing or implicit permission UI. */
@UnstableApi
interface WavPackCompanionResolver {
    /** Runs on a bounded admission worker; completion may arrive after cancellation. */
    fun resolve(request: WavPackCompanionRequest, completion: (WavPackCompanionResult) -> Unit): WavPackResolution
}

@UnstableApi
fun interface WavPackResolution { fun cancel() }

@UnstableApi
class WavPackCompanionRequest(val associationKey: String?, val mainResource: LocalResourceReceipt,
    val attemptToken: String, val kind: String = "wavpack_correction") {
    init { require((associationKey == null || (associationKey.isNotBlank() && associationKey.length <= 256)) && attemptToken.isNotBlank() && attemptToken.length <= 128) }
    override fun toString(): String = "WavPackCompanionRequest(associationKey=<redacted>, attemptToken=<redacted>, kind=$kind)"
}

/** Expected hashes must come from a trusted association, not from self-certifying a pair. */
@UnstableApi
sealed interface WavPackCompanionResult {
    data object Absent : WavPackCompanionResult
    class Corrected(val correction: DataSpec, val associationId: String, expectedMainSha256: ByteArray,
        expectedCorrectionSha256: ByteArray) : WavPackCompanionResult {
        private val main = expectedMainSha256.copyOf()
        private val correctionHash = expectedCorrectionSha256.copyOf()
        init { require(associationId.matches(Regex("[A-Za-z0-9._:-]{1,128}")) && main.size == 32 && correctionHash.size == 32) }
        fun expectedMainSha256(): ByteArray = main.copyOf()
        fun expectedCorrectionSha256(): ByteArray = correctionHash.copyOf()
    }
    data class MainOnlyLossy(val explicitPlanId: String) : WavPackCompanionResult {
        init { require(explicitPlanId.matches(Regex("[A-Za-z0-9._:-]{1,128}"))) }
    }
    data class Refused(val reason: String) : WavPackCompanionResult {
        init { require(reason.isNotBlank() && reason.length <= 256) }
    }
}
