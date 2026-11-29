package dev.usbdac.formats.gme

/** This first profile publishes signed 16-bit stereo frames through a policy interval. */
public data class GmePlan(val intervalFrames: Long, val sampleRate: Int = 48000) {
    init { require(sampleRate == 48000 && intervalFrames in 1..(Int.MAX_VALUE.toLong() / 2)) }
}
public data class GmeInfo(
    val programs: Int, val program: Int, val sampleRate: Int, val frameCursor: Long,
    val generatedFrames: Long, val intervalFrames: Long, val epoch: Long,
    val engineEndedEarly: Boolean, val compressed: Boolean,
    val lengthMs: Int, val introMs: Int, val loopMs: Int, val estimatedPlayMs: Int,
    val system: String, val game: String, val song: String, val author: String,
    val copyright: String, val comment: String, val dumper: String,
    val sourceSha256: String, val innerSha256: String,
    val active: Boolean, val autoloadLimit: Boolean, val equalizerTreble: Double, val equalizerBass: Double,
    val sourceToken: String, val grantOffset: Long, val grantLength: Long,
) {
    /** Fixed requested settings plus source/program identity; no natural-duration claim. */
    public val settingsIdentity: String get() =
        "gme-0.6.5:nuked:${sourceToken.length}:$sourceToken:$grantOffset:$grantLength:$sourceSha256:$innerSha256:$program:$intervalFrames:48000:stereo:tempo1:accuracy1:echo-disabled0:depth0:eq0,90:ignore-silence:autoload0:no-fade:fixed:q1024:v1"
}
public enum class GmeFailure {
    SOURCE_IO, SOURCE_CHANGED, UNSUPPORTED_PROFILE, INVALID_SUBSONG, CORRUPT_DATA,
    RESOURCE_LIMIT, CANCELLED, SEEK_UNAVAILABLE, RENDER_FAILURE, RETIREMENT_FAILED,
    RETIREMENT_UNRESOLVED, INVALID_ARGUMENT, CLOSED, BUSY, UNKNOWN,
}
public class GmeException(public val reason: String, cause: Throwable? = null) : Exception(reason, cause) {
    public val failure: GmeFailure = when (reason.substringBefore(':')) {
        "source_io" -> GmeFailure.SOURCE_IO
        "source_changed" -> GmeFailure.SOURCE_CHANGED
        "unsupported_profile" -> GmeFailure.UNSUPPORTED_PROFILE
        "invalid_subsong" -> GmeFailure.INVALID_SUBSONG
        "corrupt_data" -> GmeFailure.CORRUPT_DATA
        "resource_limit" -> GmeFailure.RESOURCE_LIMIT
        "cancelled" -> GmeFailure.CANCELLED
        "seek_unavailable" -> GmeFailure.SEEK_UNAVAILABLE
        "render_failure" -> GmeFailure.RENDER_FAILURE
        "retirement_failed" -> GmeFailure.RETIREMENT_FAILED
        "retirement_unresolved" -> GmeFailure.RETIREMENT_UNRESOLVED
        "invalid_argument" -> GmeFailure.INVALID_ARGUMENT
        "closed" -> GmeFailure.CLOSED
        "busy" -> GmeFailure.BUSY
        else -> GmeFailure.UNKNOWN
    }
}

public enum class GmeSourceProfile { VGM_PSG, NSF1_NTSC_APU, NSFE_NTSC_APU, SPC, GBS, HES, AY, KSS, SAP, VGM_YM2612 }
public class GmeProgramTable internal constructor(
    public val profile: GmeSourceProfile,
    public val logicalCount: Int,
    public val physicalCount: Int,
    public val defaultPhysical: Int,
    public val mapSha256: String,
    rawNsfHeaderFields: ByteArray,
    sourceAuth: List<String>,
) {
    private val raw = rawNsfHeaderFields.copyOf()
    public val rawNsfHeaderFields: ByteArray get() = raw.copyOf()
    public val sourceAuth: List<String> = java.util.Collections.unmodifiableList(sourceAuth.toList())
}
public data class GmeProgramInfo(
    val logical: Int, val physical: Int, val defaultPhysical: Int,
    val sourceTimeMs: Int?, val sourceLabel: String?, val stableId: String,
    val profile: GmeSourceProfile, val sourceSha256: String, val mapSha256: String,
)
