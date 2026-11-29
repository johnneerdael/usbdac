package dev.usbdac.player.digital

import android.media.AudioDeviceInfo
import android.os.Build

/** Android attachment identifiers are valid only for the route generation that observed them. */
data class DigitalDeviceIdentity(val id: Int, val type: Int, val address: String?) {
    companion object {
        fun from(device: AudioDeviceInfo) = DigitalDeviceIdentity(device.id, device.type, if (Build.VERSION.SDK_INT >= 28) device.address.orEmpty() else null)
        fun isDigital(type: Int) = type == AudioDeviceInfo.TYPE_HDMI || type == AudioDeviceInfo.TYPE_HDMI_ARC ||
            type == AudioDeviceInfo.TYPE_LINE_DIGITAL || (Build.VERSION.SDK_INT >= 31 && type == AudioDeviceInfo.TYPE_HDMI_EARC)
    }
}

data class DigitalProfile(
    val encoding: Int,
    val sampleRates: Set<Int>,
    val channelMasks: Set<Int>,
    val channelIndexMasks: Set<Int>,
    val encapsulationType: Int?,
    val evidence: String,
) {
    /** Unspecified arrays never establish a positive exact profile match. */
    fun proves(encoding: Int, rate: Int, mask: Int) = this.encoding == encoding && rate in sampleRates && mask in channelMasks
}

data class DigitalRouteSnapshot(
    val generation: Long,
    val requested: DigitalDeviceIdentity,
    val productName: String,
    val apiLevel: Int,
    val observedAtElapsedMs: Long,
    val profiles: List<DigitalProfile>,
    val evidence: String,
    val topology: String? = null,
    val buildFingerprint: String = Build.FINGERPRINT ?: "unknown",
    val platformProfiles: List<DigitalProfile> = emptyList(),
    val virtualOnly: Boolean = false,
)

enum class RouteConfirmation { STRICT_BEFORE_PAYLOAD, OBSERVATIONAL }
enum class DigitalTransport { PLATFORM_PCM, PLATFORM_ENCODED, CUSTOM_IEC }
enum class DigitalFailure { ROUTE_UNVERIFIED, ROUTE_MISMATCH, ROUTE_INVALIDATED, POLICY_CHANGED, LEASE_UNAVAILABLE, ATTENUATION_UNAVAILABLE, RETIREMENT_UNRESOLVED, PHYSICAL_WRITE_FAILED }

data class DigitalPlaybackPlan(
    val generation: Long,
    val route: DigitalRouteSnapshot,
    val confirmation: RouteConfirmation,
    val transport: DigitalTransport,
    val encoding: Int,
    val sampleRate: Int,
    val channelMask: Int,
    val sourceMime: String,
    val directSupport: DirectSupport = DirectSupport.Unavailable("Not queried"),
    val allowDecodedFallback: Boolean = false,
    val customIecEnabled: Boolean = false,
    /** Explicitly authorize stock PCM processing to narrow decoded material to PCM16. */
    val allowPcm16Conversion: Boolean = false,
) {
    init {
        require(route.generation == generation && (DigitalDeviceIdentity.isDigital(route.requested.type) || (transport == DigitalTransport.CUSTOM_IEC && route.virtualOnly)))
        require(sampleRate > 0 && channelMask != 0)
        require(customIecEnabled == (transport == DigitalTransport.CUSTOM_IEC)) { "IEC requires an explicit matching plan" }
        require(!allowDecodedFallback) { "Digital decoded fallback is not available in this milestone" }
    }
}

/** Route observations bound to this player/plan, not proof of receiver decoding or rendering. */
data class DigitalRouteEvidence(
    val generation: Long,
    val requested: DigitalDeviceIdentity,
    val observed: DigitalDeviceIdentity?,
    val confirmation: RouteConfirmation,
    val lastConfirmedElapsedMs: Long?,
    val invalidatedElapsedMs: Long?,
    val failure: DigitalFailure?,
    val acceptedBytes: Long,
    val confirmed: Boolean = false,
    val observedEndpoints: List<DigitalDeviceIdentity> = emptyList(),
    val observationCoverage: String = "singular_mirroring_unknown",
    val limitation: String = "A route change can race a successful write; submitted payload cannot be withdrawn.",
)
