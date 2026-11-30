package dev.usbdac.player.digital

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.os.Handler
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioOutput
import androidx.media3.exoplayer.audio.AudioOutputProvider
import androidx.media3.exoplayer.audio.AudioTrackAudioOutputProvider
import java.util.concurrent.atomic.AtomicBoolean

/** A per-player stock provider with exact policy filtering and a pre-write route barrier. */
@UnstableApi
class DigitalAudioOutputProvider(
    context: Context,
    private val selectedDevice: AudioDeviceInfo,
    private val plan: DigitalPlaybackPlan,
    private val lease: DigitalLease,
    private val generation: () -> Long,
    private val handler: Handler,
    private val intent: DigitalPlaybackIntent,
    private val onChanged: () -> Unit,
    private val onFailure: (DigitalFailure) -> Unit,
    private val onEvidence: (DigitalRouteEvidence) -> Unit,
    private val stock: AudioTrackAudioOutputProvider = AudioTrackAudioOutputProvider.Builder(context).build(),
    private val configurationBridge: dev.usbdac.player.DigitalOutputLeaseBridge? = null,
    private val onPcmOutput: (dev.usbdac.player.DigitalPcmOutputEvidence) -> Unit = {},
    private val admissionCurrent: () -> Boolean = { true },
) : AudioOutputProvider by stock {
    private val retirement = DigitalPlaybackRetirement()
    private val released = AtomicBoolean(false)
    private val releaseComplete = AtomicBoolean(false)
    private var releaseFailure: Throwable? = null
    private val terminal = AtomicBoolean(false)
    private var preparedConfiguration: dev.usbdac.player.DigitalConfigurationKey? = null
    @Synchronized internal fun bindPreparedConfiguration(key: dev.usbdac.player.DigitalConfigurationKey) {
        check(!released.get() && configurationBridge?.isCurrentConfiguration(key) == true)
        preparedConfiguration = key
    }
    private val configuredOutputs = java.util.IdentityHashMap<AudioOutputProvider.OutputConfig, dev.usbdac.player.DigitalConfigurationKey>()
    private data class PcmReceiptEntry(val track: android.media.AudioTrack, val guard: RouteGuardedAudioOutput,
        val key: dev.usbdac.player.DigitalConfigurationKey, val retired: AtomicBoolean)
    private val pcmReceipts = java.util.IdentityHashMap<AudioOutput, PcmReceiptEntry>()
    /** The endpoint supplies its exact source/visit/numeric authority, not application assertions. */
    internal fun pcmPhysicalReceipt(output: AudioOutput, key: dev.usbdac.player.DigitalConfigurationKey,
        current: () -> Boolean, permits: (dev.usbdac.media3.PcmTargetWriteContext) -> Boolean): dev.usbdac.player.AudioOutputPcmPhysicalReceipt? {
        val entry = synchronized(pcmReceipts) {
            val candidate = pcmReceipts[output]
            if (candidate?.key !== key || configurationBridge?.isCurrentConfiguration(key) != true) null
            else pcmReceipts.remove(output)
        } ?: return null
        return object : dev.usbdac.player.AudioOutputPcmPhysicalReceipt {
            private var epoch: dev.usbdac.media3.PcmTargetWriteContext? = null
            override fun readRawHead(): Long? = try {
                if (entry.track.state != android.media.AudioTrack.STATE_INITIALIZED) null
                else entry.track.playbackHeadPosition.toLong() and 0xffff_ffffL
            } catch (_: RuntimeException) { null }
            override fun releaseProved() = entry.retired.get() && RetirementProof.provesReleased(runCatching { entry.track.state }.getOrNull())
            override fun admissionCurrent() = current() && admissionCurrent.invoke() && generation() == plan.generation &&
                configurationBridge?.isCurrentConfiguration(key) == true
            @Synchronized override fun ownsEpoch(context: dev.usbdac.media3.PcmTargetWriteContext): Boolean {
                if (!admissionCurrent() || !permits(context)) return false
                val prior = epoch
                if (prior == null) { epoch = context; return true }
                return context.sameOutputEpoch(prior)
            }
            @Synchronized override fun onFlush() { epoch = null }
            override fun provesWrite(buffer: java.nio.ByteBuffer, before: Int, after: Int, failure: Throwable?) =
                failure != null && entry.guard.consumePreDelegateRefusal(buffer, before, after, failure)
        }
    }
    internal fun failPlan(reason: DigitalFailure) { if (terminal.compareAndSet(false, true)) onFailure(reason) }
    init { require(DigitalDeviceIdentity.from(selectedDevice) == plan.route.requested) }
    @Synchronized override fun release() {
        if (releaseComplete.get()) return
        releaseFailure?.let { throw IllegalStateException("Digital provider retirement unresolved", it) }
        released.set(true); retirement.closeAdmission(); preparedConfiguration = null
        synchronized(configuredOutputs) { configuredOutputs.clear() }
        try { stock.release(); releaseComplete.set(true) }
        catch (failure: Throwable) { releaseFailure = failure; throw failure }
    }
    @Synchronized internal fun retirementProved(): Boolean {
        val proved = releaseComplete.get() && runCatching { retirement.quiescent(stock.hasPendingReleases()) }.getOrDefault(false)
        if (proved) synchronized(pcmReceipts) { pcmReceipts.clear() }
        return proved
    }
    override fun hasPendingReleases(): Boolean = stock.hasPendingReleases() || (!terminal.get() && lease.isRetiring(plan.generation))
    private fun permitted(config: AudioOutputProvider.FormatConfig): Boolean {
        val format = config.format
        if (released.get() || terminal.get() || !admissionCurrent() || generation() != plan.generation || config.enableOffload || config.enableTunneling || format.sampleRate != plan.sampleRate) return false
        val direct = plan.directSupport as? DirectSupport.Queried
        if (plan.transport == DigitalTransport.PLATFORM_ENCODED && (direct == null ||
            config.audioAttributes.usage != direct.usage || config.audioAttributes.contentType != direct.contentType ||
            direct.platformAttributes == null || config.audioAttributes.platformAudioAttributes != direct.platformAttributes)) return false
        return when (plan.transport) {
            DigitalTransport.PLATFORM_PCM -> format.sampleMimeType == MimeTypes.AUDIO_RAW && format.pcmEncoding == plan.encoding &&
                format.channelCount == Integer.bitCount(plan.channelMask) && plan.encoding in setOf(AudioFormat.ENCODING_PCM_16BIT,
                    AudioFormat.ENCODING_PCM_24BIT_PACKED, AudioFormat.ENCODING_PCM_32BIT, AudioFormat.ENCODING_PCM_FLOAT) &&
                plan.route.profiles.any { it.encapsulationType == 0 && it.proves(plan.encoding, plan.sampleRate, plan.channelMask) }
            DigitalTransport.PLATFORM_ENCODED -> {
                val encoding = digitalEncoding(format.sampleMimeType) ?: return false
                encoding == plan.encoding && format.sampleMimeType == plan.sourceMime &&
                    plan.route.profiles.any { it.encapsulationType == 0 && it.proves(encoding, plan.sampleRate, plan.channelMask) } &&
                    (plan.directSupport as? DirectSupport.Queried)?.proves(plan) == true
            }
            DigitalTransport.CUSTOM_IEC -> false
        }
    }
    override fun getFormatSupport(config: AudioOutputProvider.FormatConfig): AudioOutputProvider.FormatSupport {
        if (!permitted(config)) return AudioOutputProvider.FormatSupport.UNSUPPORTED
        val support = stock.getFormatSupport(config)
        return if (plan.transport == DigitalTransport.PLATFORM_ENCODED && support.supportLevel != AudioOutputProvider.FORMAT_SUPPORTED_DIRECTLY)
            AudioOutputProvider.FormatSupport.UNSUPPORTED else support
    }
    override fun getOutputConfig(config: AudioOutputProvider.FormatConfig): AudioOutputProvider.OutputConfig {
        if (!permitted(config)) throw AudioOutputProvider.ConfigurationException("Digital plan does not authorize format")
        val configuration = configurationBridge?.configuring() ?: preparedConfiguration?.takeIf { configurationBridge?.isCurrentConfiguration(it) == true }
        val result = stock.getOutputConfig(config)
        if (result.isOffload || result.isTunneling || result.encoding != plan.encoding || result.sampleRate != plan.sampleRate || result.channelMask != plan.channelMask)
            throw AudioOutputProvider.ConfigurationException("Stock output differs from frozen digital tuple")
        if (configuration != null && configurationBridge?.isCurrentConfiguration(configuration) == true) synchronized(configuredOutputs) {
            if (configuredOutputs.size >= 16) configuredOutputs.clear()
            configuredOutputs[result] = configuration
        }
        return result
    }
    @Synchronized override fun getAudioOutput(config: AudioOutputProvider.OutputConfig): AudioOutput {
        if (released.get() || terminal.get() || !admissionCurrent()) throw AudioOutputProvider.InitializationException(IllegalStateException("Digital plan is retired"))
        if (generation() != plan.generation) {
            failPlan(DigitalFailure.ROUTE_INVALIDATED)
            throw AudioOutputProvider.InitializationException(IllegalStateException("Digital route generation expired"))
        }
        if (config.isOffload || config.isTunneling || config.virtualDeviceId != C.INDEX_UNSET || config.encoding != plan.encoding ||
            config.sampleRate != plan.sampleRate || config.channelMask != plan.channelMask) {
            failPlan(DigitalFailure.POLICY_CHANGED)
            throw AudioOutputProvider.InitializationException(IllegalStateException("Output differs from frozen digital plan"))
        }
        // A stock retry can clone OutputConfig. Without an owned identity link the
        // retry remains eligible for playback, but cannot carry precision evidence.
        val configuration = synchronized(configuredOutputs) { configuredOutputs.remove(config) }
        if (plan.transport == DigitalTransport.PLATFORM_PCM && configurationBridge != null &&
            (configuration == null || !configurationBridge.isCurrentConfiguration(configuration)))
            throw AudioOutputProvider.InitializationException(IllegalStateException("Exact PCM configuration ownership unavailable"))
        val token = when (val attempt = lease.acquire(plan.generation)) {
            is DigitalLease.Acquisition.Acquired -> attempt.token
            DigitalLease.Acquisition.WaitingRetirement -> throw AudioOutputProvider.InitializationException(
                IllegalStateException("Matching digital output retirement pending"))
            DigitalLease.Acquisition.Unavailable -> {
                failPlan(DigitalFailure.LEASE_UNAVAILABLE)
                throw AudioOutputProvider.InitializationException(IllegalStateException("Exclusive router lease unavailable"))
            }
        }
        // Stock may create a track before it throws, and does not expose that track on failure.
        // Retain the lease and unresolved proof unless an actual output proves its own release.
        val retirementToken = retirement.opened()
        val output = try { stock.getAudioOutput(config) } catch (error: Throwable) {
            lease.beginRetirement(plan.generation, token)
            failPlan(DigitalFailure.RETIREMENT_UNRESOLVED)
            throw error
        }
        fun failIfOwned(reason: DigitalFailure) {
            if (lease.isCurrent(plan.generation, token) || lease.isRetiring(plan.generation, token)) failPlan(reason)
        }
        val retired = AtomicBoolean(false)
        val guarded = try { RouteGuardedAudioOutput(output, AndroidTrackRouteSurface(output.audioTrack), plan, lease, token, generation, handler, intent, {
            if (lease.isCurrent(plan.generation, token) || lease.isRetiring(plan.generation, token)) onChanged()
        }, { failure ->
            failIfOwned(failure)
        }, { evidence ->
            if (lease.isCurrent(plan.generation, token) || lease.isRetiring(plan.generation, token)) onEvidence(evidence)
        }, onRetired = { retired.set(true); retirement.proved(retirementToken) }) }
            catch (error: Throwable) {
                // The track exists; retirement must be observed before permitting another open.
                lease.beginRetirement(plan.generation, token)
                val cleanupConfirmed = AtomicBoolean(false)
                val cleanupTimeout = Runnable { if (!cleanupConfirmed.get()) failIfOwned(DigitalFailure.RETIREMENT_UNRESOLVED) }
                output.addListener(object : AudioOutput.Listener {
                    override fun onPositionAdvancing(playoutStartSystemTimeMs: Long) = Unit
                    override fun onOffloadDataRequest() = Unit
                    override fun onOffloadPresentationEnded() = Unit
                    override fun onUnderrun() = Unit
                    override fun onReleased() {
                        output.removeListener(this)
                        if (RetirementProof.provesReleased(runCatching { output.audioTrack.state }.getOrNull())) {
                            cleanupConfirmed.set(true); handler.removeCallbacks(cleanupTimeout); retirement.proved(retirementToken); lease.released(plan.generation, token)
                        } else failIfOwned(DigitalFailure.RETIREMENT_UNRESOLVED)
                    }
                })
                handler.postDelayed(cleanupTimeout, 5_000)
                output.release(); throw error
            }
        val actual = runCatching { output.audioTrack }.getOrNull()
        val actualMatches = actual != null && runCatching {
            actual.state == android.media.AudioTrack.STATE_INITIALIZED && actual.sampleRate == config.sampleRate &&
                actual.format.encoding == config.encoding && actual.format.channelMask == config.channelMask &&
                (config.audioSessionId == 0 || actual.audioSessionId == config.audioSessionId)
        }.getOrDefault(false)
        if (!actualMatches) {
            guarded.release(); failPlan(DigitalFailure.POLICY_CHANGED)
            throw AudioOutputProvider.InitializationException(IllegalStateException("Actual digital output tuple differs from configuration"))
        }
        if (plan.transport == DigitalTransport.PLATFORM_PCM && configuration != null)
            synchronized(pcmReceipts) { pcmReceipts[guarded] = PcmReceiptEntry(checkNotNull(actual), guarded, configuration, retired) }
        val preferred = runCatching { output.audioTrack.setPreferredDevice(selectedDevice) }
        if (preferred.getOrDefault(false) != true) {
            guarded.release()
            failPlan(DigitalFailure.ROUTE_UNVERIFIED)
            throw AudioOutputProvider.InitializationException(IllegalStateException("Preferred digital device rejected", preferred.exceptionOrNull()))
        }
        if (plan.transport == DigitalTransport.PLATFORM_PCM && configuration != null && configurationBridge?.isCurrentConfiguration(configuration) == true)
            onPcmOutput(dev.usbdac.player.DigitalPcmOutputEvidence(configuration, configuration.inputEncoding, config.encoding))
        return guarded
    }
}
