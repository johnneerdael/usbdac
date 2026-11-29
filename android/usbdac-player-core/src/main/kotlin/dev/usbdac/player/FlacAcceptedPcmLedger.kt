package dev.usbdac.player

/** Records actual sink-acknowledged frames from source-matched FLAC PCM blocks. */
internal class FlacAcceptedPcmLedger(
    private val source: AdmittedSampleStream,
    private val sourceLease: SourceStreamAdmissionIssuer.Stream,
    private val configurationIdentity: Any,
    private val trimIdentity: Any,
) {
    internal class Frontier internal constructor(
        val firstUnacceptedFrame: Long, val acceptedFrames: Long, val sampleRate: Int, val channels: Int,
        val bytesPerSample: Int, internal val configurationIdentity: Any, internal val trimIdentity: Any,
        internal val source: AdmittedSampleStream, internal val sourceLease: SourceStreamAdmissionIssuer.Stream,
    )
    private var activeIdentity: Any? = null
    private var activeSpan: RestartDecodedFrameSpan? = null
    private var acceptedInBlock = 0
    private var firstFrame: Long? = null
    private var nextFrame: Long? = null
    private var accepted = 0L
    private var failed = false
    private var frozen = false
    private var geometry: Triple<Int, Int, Int>? = null

    /** One uniquely identified codec output; a new block may follow only a fully acknowledged old one. */
    fun begin(outputIdentity: Any, span: RestartDecodedFrameSpan): Boolean {
        if (failed || frozen || !source.isCurrentStockAdmission(sourceLease) || span.decodeOnly || span.frameCount <= 0 ||
            span.configurationIdentity !== configurationIdentity || span.trimIdentity !== trimIdentity) return fail()
        val currentGeometry = Triple(span.sampleRate, span.channels, span.bytesPerSample)
        if (geometry != null && geometry != currentGeometry) return fail()
        geometry = currentGeometry
        if (activeIdentity === outputIdentity) return if (activeSpan == span && activeSpan?.configurationIdentity === span.configurationIdentity && activeSpan?.trimIdentity === span.trimIdentity) true else fail()
        if (activeSpan != null && acceptedInBlock != activeSpan?.frameCount) return fail()
        if (nextFrame != null && nextFrame != span.firstSourceFrame) return fail()
        if (firstFrame == null) firstFrame = span.firstSourceFrame
        activeIdentity = outputIdentity; activeSpan = span; acceptedInBlock = 0
        return true
    }
    /** Record only complete frames positively acknowledged by the actual sink. */
    fun accepted(outputIdentity: Any, frames: Int): Boolean {
        val span = activeSpan ?: return fail()
        if (failed || frozen || !source.isCurrentStockAdmission(sourceLease) || activeIdentity !== outputIdentity || frames < 0 || frames > span.frameCount - acceptedInBlock) return fail()
        acceptedInBlock += frames
        accepted = try { Math.addExact(accepted, frames.toLong()) } catch (_: ArithmeticException) { return fail() }
        nextFrame = try { Math.addExact(span.firstSourceFrame, acceptedInBlock.toLong()) } catch (_: ArithmeticException) { return fail() }
        return true
    }
    /** Freeze before teardown, after the exact sink has settled its accepted interval. */
    fun freezeFrontier(): Frontier? {
        val span = activeSpan ?: return null
        val first = firstFrame ?: return null
        val next = nextFrame ?: return null
        if (failed || frozen || accepted <= 0 || !source.isCurrentStockAdmission(sourceLease) || next < first) return null
        frozen = true
        return Frontier(next, accepted, span.sampleRate, span.channels, span.bytesPerSample,
            configurationIdentity, trimIdentity, source, sourceLease)
    }
    private fun fail(): Boolean { failed = true; return false }
}
