package dev.usbdac.player

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.WrappingMediaSource
import androidx.media3.exoplayer.upstream.Allocator

@OptIn(UnstableApi::class)
internal class AdmittedMediaSource(child: MediaSource, private val iecOrigin: IecSourceOrigin? = null,
    private val terminalTracker: NativeTerminalPositionTracker? = null, private val platformOutputReady: Boolean = false,
    private val stockOnly: Boolean = false, private val platformProtectedItem: Boolean = false,
    private val visitTracker: PlatformDrmSelectedVisitTracker? = null,
    private val sourceFence: PlatformDrmSelectedVisitTracker.SelectionFence? = null,
    private val admission: SourceStreamAdmissionIssuer? = null,
    private val restart: PlayerMediaSourceFactory.RestartSourceContext? = null,
    private val configuredIecUri: android.net.Uri? = null) : WrappingMediaSource(child) {
    private var sourceOwner: PlatformDrmSelectedVisitTracker.SourceOwner? = null
    private var pendingRestart = restart
    private var preparedRestart: PlayerMediaSourceFactory.RestartSourceContext? = null
    override fun prepareSourceInternal() {
        val context = pendingRestart; pendingRestart = null; preparedRestart = context
        sourceOwner = if (visitTracker != null && sourceFence != null) visitTracker.bindSourceOwner(this, sourceFence) else null
        if (context != null) check(sourceOwner != null && visitTracker?.bindRestoredSource(context.alias, context.plan, checkNotNull(sourceOwner)) == true) { "Restored source ownership unavailable" }
        super.prepareSourceInternal()
    }
    override fun createPeriod(id: MediaSource.MediaPeriodId, allocator: Allocator, startPositionUs: Long): MediaPeriod {
        return AdmittedMediaPeriod(super.createPeriod(id, allocator, startPositionUs), iecOrigin?.period(id), terminalTracker, platformOutputReady, stockOnly, platformProtectedItem, visitTracker, sourceOwner, admission, preparedRestart, configuredIecUri?.let { ConfiguredIecSourceIdentity.capture(it, id) })
    }
    override fun releasePeriod(mediaPeriod: MediaPeriod) {
        val period = mediaPeriod as AdmittedMediaPeriod
        period.releaseVisitAliases()
        super.releasePeriod(period.child)
    }
    override fun releaseSourceInternal() {
        super.releaseSourceInternal()
        sourceOwner?.let { visitTracker?.retireSourceOwner(it) }
        sourceOwner = null
        preparedRestart = null
    }
}
