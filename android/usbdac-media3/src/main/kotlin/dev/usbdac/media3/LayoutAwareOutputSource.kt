package dev.usbdac.media3

import java.util.Collections

enum class PcmLayoutSupport { UNSUPPORTED, EXACT_CACHED, EXACT_PENDING_NEGOTIATION }

/** Open failed after ownership was acquired and cleanup did not complete. */
class LayoutOpenException(message: String, val retirementUnresolved: Boolean, cause: Throwable) : Exception(message, cause)

/** One existing output and its verified producer-to-wire mapping. */
class LayoutOpenedOutput(val output: OpenedOutput, val wireLayout: PcmLayoutDescriptor, wireToProducer: List<Int>,
    val selectedReceipt: dev.usbdac.SelectedPcmLayout? = null) {
    var androidReceipt: AndroidPcmLayoutReceipt? = null
        private set
    @androidx.annotation.RestrictTo(androidx.annotation.RestrictTo.Scope.LIBRARY_GROUP)
    fun bindAndroidReceipt(receipt: AndroidPcmLayoutReceipt): LayoutOpenedOutput {
        check(androidReceipt == null); androidReceipt = receipt; return this
    }
    val wireToProducer: List<Int> = Collections.unmodifiableList(wireToProducer.also { require(it.size == wireLayout.orderedChannels.size) }.toList())
    init {
        val count = wireLayout.orderedChannels.size
        require(wireToProducer.size == count && wireToProducer.toSet() == (0 until count).toSet())
    }
}

/** Explicit capability: shape checks never open hardware. */
interface LayoutAwareOutputSource : OutputSource {
    fun layoutSupport(request: PcmLayoutRequest): PcmLayoutSupport = PcmLayoutSupport.UNSUPPORTED
    fun layoutSupportWithWidening(request: PcmLayoutRequest): PcmLayoutSupport = layoutSupport(request)
    /** A pending caller policy may be evaluated for the next output boundary without applying it. */
    fun layoutSupportAtBoundary(request: PcmLayoutRequest, allowWidening: Boolean): PcmLayoutSupport =
        if (allowWidening) layoutSupportWithWidening(request) else layoutSupport(request)
    fun openLayout(request: PcmLayoutRequest): LayoutOpenedOutput
}

/** Exact library-owned Android tuple/layout evidence; it is not a USB selector receipt. */
@androidx.annotation.RestrictTo(androidx.annotation.RestrictTo.Scope.LIBRARY_GROUP)
class AndroidPcmLayoutReceipt(
    private val output: dev.usbdac.PcmOutput,
    private val sourceRequest: dev.usbdac.StreamRequest,
    private val numeric: PcmNumericDescriptor?,
    private val physicalFormat: dev.usbdac.WriteFormat,
    private val configurationIdentity: Any,
    private val explicitPcm16Conversion: Boolean,
    private val wire: PcmLayoutDescriptor,
    wireToProducer: List<Int>,
    private val stillCurrent: (Any) -> Boolean,
) {
    private val permutation = java.util.Collections.unmodifiableList(wireToProducer.toList())
    fun proves(opened: OpenedOutput, request: PcmLayoutRequest, actual: PcmLayoutDescriptor, mapping: List<Int>): Boolean =
        opened.output === output && opened.request == sourceRequest && request.request == sourceRequest && request.numeric == numeric &&
            actual == wire && mapping == permutation && actual.evidence == PcmLayoutEvidence.SUPPLIED_OUTPUT &&
            opened.format.sampleRate == sourceRequest.sampleRate && opened.format.channels == sourceRequest.channels &&
            opened.format.validBits >= sourceRequest.bitDepth && physicalFormat.sampleRate == sourceRequest.sampleRate &&
            physicalFormat.channels == sourceRequest.channels && physicalFormat.counterRateHz == sourceRequest.sampleRate &&
            (if (explicitPcm16Conversion) physicalFormat.encoding == dev.usbdac.StreamEncoding.PCM && physicalFormat.validBits == 16 && physicalFormat.subslotBytes == 2
             else physicalFormat.encoding == sourceRequest.encoding && physicalFormat.validBits >= sourceRequest.bitDepth) &&
            stillCurrent(configurationIdentity)
}
