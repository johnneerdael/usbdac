package dev.usbdac.formats.vgmstream

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import dev.usbdac.sourceio.OwnedLocalInputLease

@OptIn(UnstableApi::class)
public data class VgmstreamMember(val name: String, val owner: OwnedLocalInputLease, val offset: Long, val length: Long)
public class VgmstreamException(
    public val code: String, cause: Throwable? = null, public val memberToken: String? = null,
    public val operation: String? = null, public val epoch: Long? = null, public val nativeStatus: Long? = null,
) : Exception(code, cause)
public data class VgmstreamSourceIdentity(val name: String, val token: String, val grantOffset: Long,
                                         val grantLength: Long, val memberOffset: Long, val memberLength: Long,
                                         val stability: String)
public data class VgmstreamPlan(val loops: Double = 1.0, val fade: Double = 0.0, val delay: Double = 0.0,
                                val ignoreLoop: Boolean = true, val ignoreFade: Boolean = false, val forever: Boolean = false) {
    init { require(loops.isFinite() && loops in 0.0..16.0 && fade.isFinite() && fade in 0.0..60.0 && delay.isFinite() && delay in 0.0..60.0) }
    internal val flags: Int get() = (if (ignoreLoop) 1 else 0) or (if (ignoreFade) 2 else 0) or (if (forever) 4 else 0)
}
public data class VgmstreamDescriptor(
    val admissionVersion: Int, val profile: Int, val channels: Int, val inputChannels: Int,
    val sampleRate: Int, val sampleFormat: Int, val sampleSize: Int, val channelLayout: Long,
    val program: Int, val programCount: Int, val streamFrames: Long, val loop: Boolean,
    val loopStart: Long, val loopEnd: Long, val playFrames: Long, val forever: Boolean, val epoch: Long,
    val sources: List<VgmstreamSourceIdentity>, val policy: VgmstreamPlan, val generatedPosition: Long,
)
public data class VgmstreamBlock(val bytes: ByteArray, val frames: Int, val done: Boolean, val epoch: Long)
