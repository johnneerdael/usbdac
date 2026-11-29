package dev.usbdac.player

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.dash.manifest.DashManifest
import androidx.media3.exoplayer.dash.manifest.DashManifestParser
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.upstream.ParsingLoadable

/** Optional SDK adapter; manifests and segment loading remain Media3-owned. */
@OptIn(UnstableApi::class)
internal class DashAdaptiveProvenanceAdapter : AdaptiveProtocolAdapter {
    override fun factory(dataSources: DataSource.Factory, state: AdaptiveManifestProvenance): MediaSource.Factory {
        state.eac3Observations.setListener(object : AdaptiveEac3ObservationStore.Listener {
            override fun onInitialization(observed: AdaptiveEac3ObservationStore.Initialization) {
                AdaptiveEac3Initialization.inspect(observed.bytes)?.let { state.observedEac3Initialization(observed, it) }
            }
            override fun planFragment(observed: AdaptiveEac3ObservationStore.FragmentHeader): AdaptiveEac3ObservationStore.FragmentPlan? =
                AdaptiveEac3Fragment.inspect(observed.bytes, observed.absoluteOffset)?.let { state.planEac3Fragment(observed, it) }
        })
        val delegate = DashManifestParser()
        val parser = ParsingLoadable.Parser<DashManifest> { uri, input ->
            val sourceEpoch = state.currentEpoch()
            val observed = ManifestEvidenceInput(input)
            val manifest = delegate.parse(uri, observed)
            try {
            val text = observed.completeText()
            val entries = ArrayList<AdaptiveManifestProvenance.Representation>()
            for (period in 0 until manifest.periodCount) {
                manifest.getPeriod(period).adaptationSets.forEachIndexed { group, adaptation ->
                    adaptation.representations.forEachIndexed { index, representation ->
                        entries.add(AdaptiveManifestProvenance.Representation("$period:$group:$index", representation.format, null, manifest.getPeriod(period), representation))
                    }
                }
            }
            state.master(sourceEpoch, text != null && !text.contains("ContentProtection", ignoreCase = true) &&
                entries.all { it.format.drmInitData == null }, entries, manifest, (0 until manifest.periodCount).map { manifest.getPeriod(it) })
            } catch (_: Exception) { state.revoke(sourceEpoch) }
            manifest
        }
        return DashMediaSource.Factory(ObservedDashChunkSourceFactory(dataSources, state.eac3Observations), dataSources).setManifestParser(parser)
    }
}
