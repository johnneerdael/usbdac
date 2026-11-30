package dev.usbdac.formats.archive

import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.source.MediaSource
import dev.usbdac.formats.essential.EssentialFormats
import dev.usbdac.formats.archive.dsd.WavPackDsdBackend
import dev.usbdac.formats.archive.dsd.DsdOriginalBackend
import dev.usbdac.formats.archive.dsd.WavPackOriginalDsdBackend
import dev.usbdac.formats.archive.dsd.DsdTransportPlan
import dev.usbdac.formats.archive.dsd.DsdAudioRenderer
import dev.usbdac.formats.archive.dsd.DsdPcmBackend
import dev.usbdac.formats.archive.dsd.DsdPcmConversionPolicy
import dev.usbdac.formats.essential.NativePeriodLifetime
import dev.usbdac.formats.essential.NativeAudioBackendRegistration
import dev.usbdac.media3.NativePcmObservationChannel
import dev.usbdac.player.DefaultSourcePlaybackExtension
import dev.usbdac.player.PlaybackExtension
import dev.usbdac.player.PlayerExtensionBinding
import dev.usbdac.player.PlayerScopedPlaybackExtension
import dev.usbdac.player.SourceDecision

/** Reusable specification; each selected Player receives its own resolver scope. */
@OptIn(UnstableApi::class)
class ArchiveFormats private constructor(private val observation: NativePcmObservationChannel?,
    private val resolver: WavPackCompanionResolver?, private val debugFault: WavPackDebugFaultFactory?,
    private val dsdPcm: DsdPcmConversionPolicy?, private val dsdTransport: DsdTransportPlan?) : PlayerScopedPlaybackExtension {
    constructor(observation: NativePcmObservationChannel? = null, resolver: WavPackCompanionResolver? = null) : this(observation, resolver, null, null, null)
    /** Explicitly authorize lossy DSD-to-PCM conversion for this Player binding. */
    constructor(dsdPcm: DsdPcmConversionPolicy, observation: NativePcmObservationChannel? = null,
        resolver: WavPackCompanionResolver? = null) : this(observation, resolver, null, dsdPcm, null)
    /** Select an explicit preserved-DSD transport on one exact USB attachment. */
    constructor(dsdTransport: DsdTransportPlan, observation: NativePcmObservationChannel? = null,
        resolver: WavPackCompanionResolver? = null) : this(observation, resolver, null, null, dsdTransport)
    override fun bindForPlayer(): PlayerExtensionBinding = bindWithAdditionalBackends(emptyList())
    /** One binding/classifier/renderer; registration identities must be distinct. */
    fun bindWithAdditionalBackends(additional: List<NativeAudioBackendRegistration>): PlayerExtensionBinding {
        val frozen = java.util.Collections.unmodifiableList(additional.toList())
        val ids = listOf("libwavpack-5.9.0-pcm") + (if (dsdPcm != null) listOf("archive-dsd-to-pcm", "archive-wavpack-dsd-to-pcm") else emptyList()) + (if (dsdTransport != null) listOf("archive-original-dsd", "archive-original-wavpack-dsd") else emptyList()) + frozen.map { it.id }
        require(ids.all { it.isNotBlank() && it.length <= 128 } && ids.toSet().size == ids.size)
        return Binding(observation, resolver, debugFault, frozen, dsdPcm, dsdTransport)
    }
    private fun unbound(): Nothing = throw IllegalStateException("ArchiveFormats must be bound to a Player")
    override fun wrapSourceFactory(stock: MediaSource.Factory, dataSources: DataSource.Factory, onDecision: (SourceDecision) -> Unit): MediaSource.Factory = unbound()
    override fun createNativeRenderer(sink: AudioSink, onDecodedOutput: (String, String, Int) -> Unit): Renderer = unbound()
    override fun isNativeFormat(format: Format): Boolean = unbound()
    override fun isRendererRetired(renderer: Renderer): Boolean = unbound()
    companion object {
        @JvmSynthetic internal fun withDebugFault(observation: NativePcmObservationChannel?, resolver: WavPackCompanionResolver,
            fault: WavPackDebugFaultFactory): ArchiveFormats = ArchiveFormats(observation, resolver, fault, null, null)
    }
}

@OptIn(UnstableApi::class)
internal class ArchiveBinding(observation: NativePcmObservationChannel?, resolver: WavPackCompanionResolver?,
    debugFault: WavPackDebugFaultFactory? = null,
    additional: List<NativeAudioBackendRegistration> = emptyList(),
    private val dsdPcm: DsdPcmConversionPolicy? = null,
    private val dsdTransport: DsdTransportPlan? = null,
    private val gate: ResolverGate = ResolverGate()) : PlayerExtensionBinding, NativePeriodLifetime, dev.usbdac.player.PlaybackRetirementBindingConsumer {
    private var bindingRetirement: dev.usbdac.player.PlaybackRetirementTicket? = null
    @Synchronized override fun bindBindingRetirement(ticket: dev.usbdac.player.PlaybackRetirementTicket) {
        check(bindingRetirement == null); bindingRetirement = ticket
    }
    private var retiring = false
    private var periods = 0
    private var closed = false
    private val preparation = if (additional.any { it.requiresOrderedPreparation }) OrderedPreparationGate() else null
    private val essential = EssentialFormats(observation, listOf(WavPackBackend(resolver, gate, debugFault)) +
        (dsdPcm?.let { listOf(DsdPcmBackend(it), WavPackDsdBackend(it)) } ?: emptyList()) +
        (dsdTransport?.let { listOf(DsdOriginalBackend(it.sourceSelection, it.revision), WavPackOriginalDsdBackend(it.revision)) } ?: emptyList()) + additional, this)
    override val extension: PlaybackExtension = dsdTransport?.let { ArchiveDsdExtension(essential, it, this) } ?: ArchiveBoundExtension(essential, this)
    @Synchronized override fun acquire(): Boolean { if (retiring) return false; periods++; return true }
    @Synchronized override fun retired() { check(periods > 0); periods--; finishIfRetired() }
    @Synchronized override fun close() { if (retiring) return; retiring = true; preparation?.stopWaiting(); finishIfRetired() }
    override fun registerPreparation() = preparation?.register()
    override fun registerPreparation(owner: dev.usbdac.media3.NativePcmOccurrence) = preparation?.register(owner)
    override fun preparationEvidence(): dev.usbdac.media3.NativePreparationEvidenceSource? = preparation
    private fun finishIfRetired() { if (retiring && periods == 0 && !closed) {
        try {
            gate.onRetired { success ->
                if (!success) bindingRetirement?.failed("archive resolver cancellation or retirement failed")
                bindingRetirement?.quiescent()
            }
            gate.close(); closed = true
        } catch (error: Throwable) { bindingRetirement?.failed("archive resolver retirement failed: ${error.javaClass.simpleName}"); throw error }
    } }
}

private typealias Binding = ArchiveBinding

@OptIn(UnstableApi::class)
private class ArchiveBoundExtension(private val essential: EssentialFormats, private val binding: ArchiveBinding) :
    DefaultSourcePlaybackExtension by essential, dev.usbdac.media3.NativePreparationEvidenceSource by essential,
    dev.usbdac.player.PlaybackRetirementRegistryConsumer by essential, dev.usbdac.player.StockSourceRetirementConsumer by essential,
    dev.usbdac.player.NativeEncodedPcmSelection by essential, dev.usbdac.player.EncodedPcmCandidateProvider by essential,
    dev.usbdac.player.PlaybackRetirementBindingConsumer by binding {
    fun bindAdmission(scope: dev.usbdac.player.BuiltinSourceAdmissionScope) {
        check(dev.usbdac.formats.essential.EssentialSourceAdmissionAdapter().bindExact(essential, scope))
    }
}

@OptIn(UnstableApi::class)
private class ArchiveDsdExtension(private val essential: EssentialFormats, private val plan: DsdTransportPlan, private val binding: ArchiveBinding) :
    DefaultSourcePlaybackExtension by essential, dev.usbdac.media3.NativePreparationEvidenceSource by essential,
    dev.usbdac.player.DsdPlaybackComponent, dev.usbdac.player.PlaybackRetirementRegistryConsumer,
    dev.usbdac.player.StockSourceRetirementConsumer by essential, dev.usbdac.player.NativeEncodedPcmSelection by essential,
    dev.usbdac.player.EncodedPcmCandidateProvider by essential,
    dev.usbdac.player.PlaybackRetirementBindingConsumer by binding {
    fun bindAdmission(scope: dev.usbdac.player.BuiltinSourceAdmissionScope) {
        check(dev.usbdac.formats.essential.EssentialSourceAdmissionAdapter().bindExact(essential, scope))
    }
    private var retirement: dev.usbdac.player.PlaybackRetirementRegistry? = null
    override fun bindPlaybackRetirement(registry: dev.usbdac.player.PlaybackRetirementRegistry) {
        check(retirement == null); retirement = registry; essential.bindPlaybackRetirement(registry)
    }
    override fun isDsdFormat(format: Format) = format.sampleMimeType == dev.usbdac.media3.ORIGINAL_DSD_MIME
    override fun createDsdRenderer(context: android.content.Context, output: dev.usbdac.player.RoutedDsdOutput): Renderer = DsdAudioRenderer(plan, output, retirement)
    override fun isDsdRendererRetired(renderer: Renderer) = (renderer as DsdAudioRenderer).isRetired()
}

@OptIn(UnstableApi::class)
class ArchiveSourceAdmissionAdapter : dev.usbdac.player.BuiltinSourceAdmissionAdapter {
    override fun bindExact(extension: PlaybackExtension, scope: dev.usbdac.player.BuiltinSourceAdmissionScope): Boolean = when (extension) {
        is ArchiveBoundExtension -> { extension.bindAdmission(scope); true }
        is ArchiveDsdExtension -> { extension.bindAdmission(scope); true }
        else -> false
    }
}
