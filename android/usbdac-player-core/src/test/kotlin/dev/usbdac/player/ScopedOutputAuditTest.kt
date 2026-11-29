package dev.usbdac.player

import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.source.MediaSource
import dev.usbdac.StreamRequest
import dev.usbdac.media3.OpenedOutput
import dev.usbdac.media3.OutputSource
import org.junit.Assert.*
import org.junit.Test

@OptIn(UnstableApi::class)
class ScopedOutputAuditTest {
    private open class Extension : PlaybackExtension {
        override fun wrapSourceFactory(stock: MediaSource.Factory, dataSources: DataSource.Factory, onDecision: (SourceDecision) -> Unit) = stock
        override fun createNativeRenderer(sink: AudioSink, onDecodedOutput: (String, String, Int) -> Unit): Renderer = error("not used")
        override fun isNativeFormat(format: Format) = false
        override fun isRendererRetired(renderer: Renderer) = true
    }
    @Test fun suppliedFactoryAndCoverageWaitForExactScopedBinding() {
        val target = object : OutputSource {
            override fun open(request: StreamRequest): OpenedOutput = error("not used")
            override fun close(output: OpenedOutput) = Unit
            override fun takeLookAgain() = false
            override fun setVolumeMultiplier(multiplier: Float) = Unit
        }
        val bound = Extension()
        val spec = object : Extension(), PlayerScopedPlaybackExtension {
            override fun bindForPlayer() = object : PlayerExtensionBinding { override val extension: PlaybackExtension = bound; override fun close() = Unit }
        }
        val audit = OutputFactoryAudit.silentSuppliedPcm("run", target, spec, "archive")
        audit.verifyComposition(target, spec)
        assertFalse(audit.snapshot().compositionVerified); assertNull(audit.snapshot().nativeCoverage)
        try { audit.beforeFactory(OutputFactoryAudit.Factory.SUPPLIED_PCM); fail("binding not verified") } catch (_: IllegalStateException) { }
        val binding = spec.bindForPlayer()
        try { audit.verifyBoundComposition(spec, binding, Extension()); fail("wrong bound instance") } catch (_: IllegalStateException) { }
        audit.verifyBoundComposition(spec, binding, bound)
        audit.beforeFactory(OutputFactoryAudit.Factory.SUPPLIED_PCM)
        assertTrue(audit.snapshot().compositionVerified); assertEquals("archive", audit.snapshot().nativeCoverage)
    }
}
