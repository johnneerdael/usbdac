package dev.usbdac.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager
import androidx.media3.exoplayer.drm.DefaultDrmSessionManagerProvider
import androidx.media3.exoplayer.drm.DrmSessionManager
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import androidx.media3.exoplayer.drm.DrmSession
import androidx.media3.exoplayer.drm.DrmSessionEventListener
import androidx.media3.exoplayer.drm.ExoMediaDrm
import androidx.media3.exoplayer.drm.FrameworkMediaDrm
import androidx.media3.exoplayer.drm.HttpMediaDrmCallback
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import java.util.IdentityHashMap
import androidx.media3.exoplayer.analytics.PlayerId
import android.os.Looper
import android.os.Handler

/** Separate normal and direct-attempt managers; opaque caller managers stay authoritative. */
@OptIn(UnstableApi::class)
internal class PlatformDrmSessionManagerProvider(
    caller: DrmSessionManagerProvider?,
    private val policy: PlatformWidevinePcmPolicy,
    private val httpFactory: DataSource.Factory? = null,
    private val loadPolicy: LoadErrorHandlingPolicy? = null,
    requestParameters: Map<String, String> = emptyMap(),
    private val configuredPolicy: ConfiguredProtectedPcmPolicy? = null,
) {
    private val requestParameters = requestParameters.toMap()
    private val receiptLock = Any()
    private val managerReceipts = IdentityHashMap<DrmSessionManager, PlatformDrmAttemptReceipt>()
    private val sessionReceipts = IdentityHashMap<DrmSession, PlatformDrmAttemptReceipt>()
    fun receiptFor(session: DrmSession): PlatformDrmAttemptReceipt? = synchronized(receiptLock) { sessionReceipts[session] }
    private fun remember(manager: DrmSessionManager, receipt: PlatformDrmAttemptReceipt) = synchronized(receiptLock) {
        managerReceipts.entries.removeAll { it.value.snapshot().released }
        if (managerReceipts.size < 256) managerReceipts[manager] = receipt
    }
    private fun remember(session: DrmSession, manager: DrmSessionManager) = synchronized(receiptLock) {
        sessionReceipts.entries.removeAll { it.value.snapshot().released }
        managerReceipts[manager]?.let { if (sessionReceipts.size < 512) sessionReceipts[session] = it }
    }
    val normal: DrmSessionManagerProvider = caller ?: if (requestParameters.isNotEmpty()) DirectProvider(false) else DefaultDrmSessionManagerProvider().apply {
        if (httpFactory != null) setDrmHttpDataSourceFactory(httpFactory)
        if (loadPolicy != null) setDrmLoadErrorHandlingPolicy(loadPolicy)
    }
    /** A custom provider's sessions cannot be recreated or modified by this wrapper. */
    val direct: DrmSessionManagerProvider? = if (caller == null) DirectProvider(true) else null

    /** Select preferred security only for an eligible protected audio format. */
    fun scoped(directIntent: () -> Boolean): DrmSessionManagerProvider = DrmSessionManagerProvider { item ->
        val ordinary = normal.get(item)
        val preferred = direct?.takeIf {
            item.localConfiguration?.drmConfiguration?.scheme == C.WIDEVINE_UUID &&
                policy.securityPreference == PlatformWidevineSecurityPreference.PREFER_L3
        }?.get(item)
        if (preferred == null || preferred === ordinary) ordinary
        else FormatScopedManager(ordinary, preferred, directIntent, policy.directAudioMimeTypes.toSet(),
            configuredPolicy?.eligibility == ProtectedPcmEligibility.READABLE_PLATFORM_AUDIO, ::remember)
    }

    /**
     * Pins the manager when the actual format binding is first preacquired or
     * acquired. Capability queries do not create an independent session choice.
     * A normal-security reset gets [normal] directly and a fresh binding.
     */
    private class FormatScopedManager(
        private val normal: DrmSessionManager,
        private val preferred: DrmSessionManager,
        private val directIntent: () -> Boolean,
        private val audioMimeTypes: Set<String>,
        private val unrestrictedReadableAudio: Boolean,
        private val onSession: (DrmSession, DrmSessionManager) -> Unit,
    ) : DrmSessionManager {
        private val lock = Any()
        private val bindings = HashMap<Format, DrmSessionManager>()
        private var preparations = 0
        private var preferredPreparations = 0
        private var preferredUnavailable = false
        private var playbackLooper: Looper? = null
        private var lifecycleGeneration = 0L

        private fun choose(format: Format): DrmSessionManager {
            val drm = format.drmInitData
            val widevine = drm != null && (0 until drm.schemeDataCount).any { drm[it].matches(C.WIDEVINE_UUID) }
            val audioEligible = format.sampleMimeType?.let { if (unrestrictedReadableAudio) it.startsWith("audio/") else it in audioMimeTypes } == true
            return if (widevine && audioEligible && !preferredUnavailable && directIntent()) preferred else normal
        }

        private fun pinned(format: Format): DrmSessionManager = synchronized(lock) {
            bindings[format] ?: if (bindings.size >= MAX_BINDINGS) normal else choose(format).also { bindings[format] = it }
        }

        /** DefaultDrmSessionManager.prepare requires its playback thread. */
        private fun resolve(format: Format): DrmSessionManager = synchronized(lock) {
            val selected = pinned(format)
            if (selected !== preferred || preferredPreparations > 0) return@synchronized selected
            if (preferredUnavailable || preparations == 0) return@synchronized normal
            try {
                repeat(preparations) {
                    try { preferred.prepare() } catch (failure: RuntimeException) {
                        // The pinned Media3 implementation increments its own count before
                        // acquiring MediaDrm, so release also the failed prepare call.
                        try { preferred.release() } catch (cleanup: RuntimeException) { failure.addSuppressed(cleanup) }
                        throw failure
                    }
                    preferredPreparations++
                }
                preferred
            } catch (_: RuntimeException) {
                repeat(preferredPreparations) { runCatching { preferred.release() } }
                preferredPreparations = 0
                preferredUnavailable = true
                bindings.replaceAll { _, manager -> if (manager === preferred) normal else manager }
                normal
            }
        }

        override fun setPlayer(playbackLooper: Looper, playerId: PlayerId) {
            normal.setPlayer(playbackLooper, playerId)
            preferred.setPlayer(playbackLooper, playerId)
            synchronized(lock) { this.playbackLooper = playbackLooper }
        }

        override fun prepare() {
            synchronized(lock) {
                normal.prepare()
                if (preferredPreparations > 0) {
                    try { preferred.prepare(); preferredPreparations++ } catch (error: RuntimeException) {
                        try { preferred.release() } catch (cleanup: RuntimeException) { error.addSuppressed(cleanup) }
                        try { normal.release() } catch (cleanup: RuntimeException) { error.addSuppressed(cleanup) }
                        throw error
                    }
                }
                preparations++
            }
        }

        override fun release() {
            synchronized(lock) {
                check(preparations > 0) { "DRM manager released without preparation" }
                preparations--
                try {
                    if (preferredPreparations > 0) { preferredPreparations--; preferred.release() }
                } finally {
                    try { normal.release() } finally {
                        if (preparations == 0) {
                            bindings.clear(); preferredUnavailable = false
                            lifecycleGeneration = Math.addExact(lifecycleGeneration, 1L)
                        }
                    }
                }
            }
        }

        override fun getCryptoType(format: Format): Int {
            return normal.getCryptoType(format)
        }

        override fun preacquireSession(
            eventDispatcher: DrmSessionEventListener.EventDispatcher?, format: Format,
        ): DrmSessionManager.DrmSessionReference {
            val selected = pinned(format)
            if (selected !== preferred) return selected.preacquireSession(eventDispatcher, format)
            val looper = synchronized(lock) { playbackLooper } ?: return DrmSessionManager.DrmSessionReference.EMPTY
            if (Looper.myLooper() === looper) return resolve(format).preacquireSession(eventDispatcher, format)
            val reference = DeferredReference()
            val generation = synchronized(lock) { lifecycleGeneration }
            val posted = Handler(looper).post {
                synchronized(lock) {
                    if (preparations == 0 || lifecycleGeneration != generation || reference.isReleased()) {
                        reference.attach(DrmSessionManager.DrmSessionReference.EMPTY)
                    } else {
                        val delegate = try { resolve(format).preacquireSession(eventDispatcher, format) }
                        catch (_: RuntimeException) { DrmSessionManager.DrmSessionReference.EMPTY }
                        reference.attach(delegate)
                    }
                }
            }
            return if (posted) reference else DrmSessionManager.DrmSessionReference.EMPTY
        }

        override fun acquireSession(
            eventDispatcher: DrmSessionEventListener.EventDispatcher?, format: Format,
        ): DrmSession? {
            val selected = resolve(format)
            return selected.acquireSession(eventDispatcher, format)?.also { onSession(it, selected) }
        }

        private class DeferredReference : DrmSessionManager.DrmSessionReference {
            private var released = false
            private var delegate: DrmSessionManager.DrmSessionReference? = null
            @Synchronized fun isReleased(): Boolean = released
            @Synchronized fun attach(value: DrmSessionManager.DrmSessionReference) {
                if (released) value.release() else delegate = value
            }
            @Synchronized override fun release() {
                if (released) return
                released = true
                delegate?.release()
                delegate = null
            }
        }

        companion object { private const val MAX_BINDINGS = 256 }
    }

    private inner class DirectProvider(private val preferDirectSecurity: Boolean) : DrmSessionManagerProvider {
        override fun get(mediaItem: MediaItem): DrmSessionManager {
            val config = requireNotNull(mediaItem.localConfiguration).drmConfiguration
                ?: return DrmSessionManager.DRM_UNSUPPORTED
            val receipt = PlatformDrmAttemptReceipt()
            return create(config, receipt).also { remember(it, receipt) }
        }

        private fun create(config: MediaItem.DrmConfiguration, receipt: PlatformDrmAttemptReceipt): DrmSessionManager {
            val callback = HttpMediaDrmCallback(config.licenseUri?.toString(), config.forceDefaultLicenseUri,
                httpFactory ?: DefaultHttpDataSource.Factory())
            config.licenseRequestHeaders.forEach { (name, value) -> callback.setKeyRequestProperty(name, value) }
            val cdmProvider = ExoMediaDrm.Provider { uuid ->
                val cdm = FrameworkMediaDrm.DEFAULT_PROVIDER.acquireExoMediaDrm(uuid)
                if (preferDirectSecurity && uuid == C.WIDEVINE_UUID && policy.securityPreference == PlatformWidevineSecurityPreference.PREFER_L3) {
                    try { cdm.setPropertyString("securityLevel", "L3"); receipt.preference(PlatformDrmAttemptReceipt.Preference.APPLIED) }
                    catch (_: RuntimeException) {
                        receipt.preference(PlatformDrmAttemptReceipt.Preference.REFUSED)
                        cdm.release()
                        return@Provider ObservedPlatformMediaDrm(FrameworkMediaDrm.DEFAULT_PROVIDER.acquireExoMediaDrm(uuid), receipt)
                    }
                }
                ObservedPlatformMediaDrm(cdm, receipt)
            }
            val builder = DefaultDrmSessionManager.Builder()
                .setUuidAndExoMediaDrmProvider(config.scheme, cdmProvider)
                .setMultiSession(config.multiSession)
                .setPlayClearSamplesWithoutKeys(config.playClearContentWithoutKey)
                .setUseDrmSessionsForClearContent(*config.forcedSessionTrackTypes.toIntArray())
            if (requestParameters.isNotEmpty()) builder.setKeyRequestParameters(HashMap(requestParameters))
            if (loadPolicy != null) builder.setLoadErrorHandlingPolicy(loadPolicy)
            return builder.build(ObservedPlatformDrmCallback(callback, receipt)).apply { setMode(DefaultDrmSessionManager.MODE_PLAYBACK, config.keySetId) }
        }
    }
}
