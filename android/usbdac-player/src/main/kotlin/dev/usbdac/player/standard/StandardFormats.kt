package dev.usbdac.player.standard

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.source.MediaSource
import dev.usbdac.formats.archive.ArchiveFormats
import dev.usbdac.formats.archive.WavPackCompanionResolver
import dev.usbdac.formats.archive.dsd.DsdPcmConversionPolicy
import dev.usbdac.formats.archive.dsd.DsdTransportPlan
import dev.usbdac.formats.fluidsynth.FluidSynthBackend
import dev.usbdac.formats.fluidsynth.FluidSynthSelection
import dev.usbdac.formats.gme.GmeBackend
import dev.usbdac.formats.gme.GmeSelection
import dev.usbdac.formats.openmpt.OpenMptRegistration
import dev.usbdac.formats.sid.SidBackend
import dev.usbdac.formats.sid.SidRomProvider
import dev.usbdac.formats.sid.SidSelection
import dev.usbdac.formats.vgmstream.VgmstreamRegistration
import dev.usbdac.formats.vgmstream.VgmstreamSelection
import dev.usbdac.media3.NativePcmObservationChannel
import dev.usbdac.player.DisablePlaylistPreloading
import dev.usbdac.player.PlayerExtensionBinding
import dev.usbdac.player.PlayerScopedPlaybackExtension
import dev.usbdac.player.SourceDecision

/** One opt-in standard PCM binding; IEC and physical outputs are never selected here. */
@OptIn(UnstableApi::class)
public class StandardFormats(
    context:Context,
    observation:NativePcmObservationChannel?=null,
    resolver:WavPackCompanionResolver?=null,
    dsdPcm:DsdPcmConversionPolicy=DsdPcmConversionPolicy(),
    midiSelections:Map<String,FluidSynthSelection> = emptyMap(),
    gmeSelections:Map<String,GmeSelection> = emptyMap(),
    sidSelections:Map<String,SidSelection> = emptyMap(),
    defaultSidRoms:SidRomProvider?=null,
    defaultSidRomIdentity:String?=null,
    gameStreamSelections:Map<String,VgmstreamSelection> = emptyMap(),
    dsdTransport:DsdTransportPlan? = null,
) : PlayerScopedPlaybackExtension, DisablePlaylistPreloading {
    private val application=context.applicationContext
    private val archive=if (dsdTransport == null) ArchiveFormats(dsdPcm,observation,resolver) else ArchiveFormats(dsdTransport,observation,resolver)
    private val midi=midiSelections.toMap();private val gme=gmeSelections.toMap();private val sid=sidSelections.toMap();private val game=gameStreamSelections.toMap()
    private val romProvider=defaultSidRoms;private val romIdentity=defaultSidRomIdentity
    override fun bindForPlayer():PlayerExtensionBinding = archive.bindWithAdditionalBackends(listOf(
        OpenMptRegistration.create(), FluidSynthBackend(application,midi), GmeBackend(gme), SidBackend(sid,romProvider,romIdentity),
        VgmstreamRegistration.create(game)
    ))
    private fun unbound():Nothing=throw IllegalStateException("StandardFormats must be bound to a Player")
    override fun wrapSourceFactory(stock:MediaSource.Factory,dataSources:DataSource.Factory,onDecision:(SourceDecision)->Unit):MediaSource.Factory=unbound()
    override fun createNativeRenderer(sink:AudioSink,onDecodedOutput:(String,String,Int)->Unit):Renderer=unbound()
    override fun isNativeFormat(format:Format):Boolean=unbound()
    override fun isRendererRetired(renderer:Renderer):Boolean=unbound()
}
