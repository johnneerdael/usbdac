package dev.usbdac.player.runtime

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.util.concurrent.atomic.AtomicLong
import dev.usbdac.player.standard.freeze

/** Metadata operations are synchronous and never wait for the main Looper. */
object RustPlaybackRuntime {
    private enum class Registration { UNBOUND, REGISTERING, COMMITTED, FAILED }
    private var registration = Registration.UNBOUND
    private var registrationCookie = 0L
    private var registrationToken = 0L
    private val nextId = AtomicLong(1)
    private val runtimes = mutableMapOf<Long, Runtime>()
    private var activeRuntime = 0L
    private val configuredAliases = mutableSetOf<Long>()
    // Process-scoped identity tombstones prevent reuse even after a handle is disposed.
    private val usedConfiguredBindings = ConfiguredBindingTombstones<RustConfiguredPlaybackBinding>()
    private val usedConfiguredLeases = ConfiguredBindingTombstones<ConfiguredPlaybackHostLease>()
    private val usedConfiguredDrm = ConfiguredBindingTombstones<RustPlatformDrmBinding>()
    private fun allocate(): Long {
        while (true) {
            val n = nextId.get()
            if (n <= 0 || n == Long.MAX_VALUE) return 0
            if (nextId.compareAndSet(n, n + 1)) return n
        }
    }
    @JvmStatic @Synchronized fun claimRegistration(cookie: Long, major: Int, minor: Int): Long {
        if (cookie == 0L || major != PlaybackWireIds.MAJOR || minor < 0 || minor > PlaybackWireIds.MINOR) return Long.MIN_VALUE
        return when (registration) {
            Registration.UNBOUND -> {
                val token = allocate(); if (token == 0L) return Long.MIN_VALUE
                registrationCookie = cookie; registrationToken = token; registration = Registration.REGISTERING; token
            }
            Registration.REGISTERING -> if (cookie == registrationCookie) 0 else Long.MIN_VALUE
            Registration.COMMITTED -> if (cookie == registrationCookie) -registrationToken else Long.MIN_VALUE
            Registration.FAILED -> Long.MIN_VALUE
        }
    }
    @JvmStatic @Synchronized fun commitRegistration(token: Long) {
        check(registration == Registration.REGISTERING && token == registrationToken)
        registration = Registration.COMMITTED
    }
    @JvmStatic @Synchronized fun abortRegistration(token: Long, failureCode: Int) {
        if (registration == Registration.REGISTERING && token == registrationToken) registration = Registration.FAILED
    }
    @JvmStatic @Synchronized fun attach(context: Context, major: Int, minor: Int): Long {
        if (registration != Registration.COMMITTED || major != PlaybackWireIds.MAJOR || minor !in 0..PlaybackWireIds.MINOR) return 0
        val looper = Looper.getMainLooper() ?: return 0
        if (!looper.thread.isAlive) return 0
        val customization = RuntimeBuilderCustomization.capture(context)
        val sourceHost = if (minor >= 2) context.applicationContext as? RustStandardSourceHost else null
        if (activeRuntime != 0L) {
            val existing = runtimes[activeRuntime] ?: return 0
            if (minor >= 2 && existing.sourceHost != null && existing.sourceHost !== sourceHost) return 0
            if ((existing.customization == null) != (customization == null) ||
                (existing.customization != null && !existing.customization.matches(context))) return 0
            if (existing.attachments == Int.MAX_VALUE) return 0
            if (minor >= 2) existing.sourceHost = sourceHost
            if (minor == PlaybackWireIds.CONFIGURED_MINOR) {
                val alias = allocate(); if (alias == 0L) return 0
                existing.attachments++; runtimes[alias] = existing; configuredAliases.add(alias)
                return alias
            }
            existing.attachments++
            existing.legacyAttachments++
            return activeRuntime
        }
        val id = allocate(); if (id == 0L) return 0
        val runtime = Runtime(context.applicationContext, Handler(looper), customization, sourceHost)
        runtime.legacyAttachments = if (minor == PlaybackWireIds.CONFIGURED_MINOR) 0 else 1
        runtimes[id] = runtime
        activeRuntime = id
        if (minor == PlaybackWireIds.CONFIGURED_MINOR) {
            val alias = allocate(); if (alias == 0L) { runtimes.remove(id); activeRuntime = 0; return 0 }
            runtimes[alias] = runtime; configuredAliases.add(alias)
            return alias
        }
        return id
    }
    /** Refuse to release the last attachment while any player still owns resources. */
    @JvmStatic @Synchronized fun releaseRuntime(runtimeToken: Long): Int {
        val runtime = runtimes[runtimeToken] ?: return PlaybackWireIds.STALE
        if (runtimeToken in configuredAliases) {
            if (runtime.handles.values.any { it.ownsRuntime(runtimeToken) } || (runtime.configuredFactoriesByAlias[runtimeToken] ?: 0) != 0 ||
                runtime.configuredOrphanOwners.containsValue(runtimeToken)) return PlaybackWireIds.UNAVAILABLE
            configuredAliases.remove(runtimeToken); runtimes.remove(runtimeToken)
            if (runtime.attachments > 1) { runtime.attachments--; return PlaybackWireIds.ACK }
            if (runtime.handles.isNotEmpty() || runtime.pendingDrmRegistrations != 0 || runtime.orphanDrmBindings.isNotEmpty() || runtime.pendingConfiguredFactories != 0 || runtime.orphanConfiguredBindings.isNotEmpty()) {
                configuredAliases.add(runtimeToken); runtimes[runtimeToken] = runtime; return PlaybackWireIds.UNAVAILABLE
            }
            runtimes.remove(activeRuntime); activeRuntime = 0
            return PlaybackWireIds.ACK
        }
        if (runtime.legacyAttachments <= 0) return PlaybackWireIds.STALE
        if (runtime.legacyAttachments == 1 && runtime.handles.values.any { it.ownsRuntime(runtimeToken) }) return PlaybackWireIds.UNAVAILABLE
        if (runtime.attachments > 1) { runtime.attachments--; runtime.legacyAttachments--; return PlaybackWireIds.ACK }
        if (runtime.handles.isNotEmpty() || runtime.pendingDrmRegistrations != 0 || runtime.orphanDrmBindings.isNotEmpty() || runtime.pendingConfiguredFactories != 0 || runtime.orphanConfiguredBindings.isNotEmpty()) return PlaybackWireIds.UNAVAILABLE
        runtimes.remove(runtimeToken)
        activeRuntime = 0
        return PlaybackWireIds.ACK
    }
    @JvmStatic @Synchronized fun reservePlayback(runtimeToken: Long, createCommandId: Long): Long =
        reserve(runtimeToken, createCommandId, 0)
    @JvmStatic @Synchronized fun reservePlaybackSelected(runtimeToken: Long, createCommandId: Long): Long =
        reserve(runtimeToken, createCommandId, 1)
    @JvmStatic @Synchronized fun reservePlaybackStandard(runtimeToken: Long, createCommandId: Long): Long =
        reserve(runtimeToken, createCommandId, 2)
    @JvmStatic @Synchronized fun reservePlaybackDsdStandard(runtimeToken: Long, createCommandId: Long): Long =
        reserve(runtimeToken, createCommandId, 3)
    @JvmStatic @Synchronized fun reservePlaybackRetirement(runtimeToken: Long, createCommandId: Long): Long =
        reserve(runtimeToken, createCommandId, 4)
    @JvmStatic @Synchronized fun reservePlaybackPlatformDrm(runtimeToken: Long, createCommandId: Long): Long =
        reserve(runtimeToken, createCommandId, 5)
    @JvmStatic @Synchronized fun reservePlaybackConfigured(runtimeToken: Long, createCommandId: Long): Long =
        if (PlaybackWireIds.MINOR >= PlaybackWireIds.CONFIGURED_MINOR && runtimeToken in configuredAliases) reserve(runtimeToken, createCommandId, 6) else 0
    /** Reserve a fresh object for one handle; no host callback runs under the registry lock. */
    @JvmStatic fun bindConfiguredPlayback(runtimeToken: Long, playbackToken: Long, binding: RustConfiguredPlaybackBinding): Long =
        bindConfigured(runtimeToken, playbackToken, binding, false)
    private fun bindConfigured(runtimeToken: Long, playbackToken: Long, binding: RustConfiguredPlaybackBinding, fromFactory: Boolean): Long {
        if (PlaybackWireIds.MINOR < PlaybackWireIds.CONFIGURED_MINOR) return 0
        val config = try { binding.configuration.freeze() } catch (error: Throwable) { rethrowFatal(error); return 0 }
        return synchronized(this) {
            val runtime = runtimes[runtimeToken] ?: return@synchronized 0L
            if (runtimeToken !in configuredAliases) return@synchronized 0L
            val handle = runtime.handles[playbackToken]?.takeIf { it.ownsRuntime(runtimeToken) } ?: return@synchronized 0L
            if (usedConfiguredBindings.contains(binding)) return@synchronized 0L
            val id = allocate()
            if (id == 0L || !usedConfiguredBindings.add(binding)) return@synchronized 0L
            if (!handle.bindConfigured(id, binding, config, fromFactory)) { usedConfiguredBindings.remove(binding); return@synchronized 0L }
            runtime.configuredBindings[binding] = playbackToken
            id
        }
    }
    /** Claim concrete lease and DRM object identities after host code has returned on the owner handler. */
    internal fun claimConfiguredLease(runtimeToken: Long, playbackToken: Long, lease: ConfiguredPlaybackHostLease,
        drm: RustPlatformDrmBinding?): Boolean = synchronized(this) {
        val runtime = runtimes[runtimeToken] ?: return@synchronized false
        if (runtimeToken !in configuredAliases || runtime.handles[playbackToken]?.ownsRuntime(runtimeToken) != true ||
            usedConfiguredLeases.contains(lease) || (drm != null && (usedConfiguredDrm.contains(drm) || runtime.drmBindings.containsKey(drm)))) return@synchronized false
        if (!usedConfiguredLeases.add(lease)) return@synchronized false
        if (drm != null && !usedConfiguredDrm.add(drm)) { usedConfiguredLeases.remove(lease); return@synchronized false }
        runtime.configuredLeases[lease] = playbackToken
        if (drm != null) runtime.drmBindings[drm] = playbackToken
        true
    }
    /** Resolve a fresh Application host binding without holding the runtime registry lock. */
    @JvmStatic fun registerConfiguredPlayback(runtimeToken: Long, playbackToken: Long, command: ByteArray): Long {
        val decoded = try { PlaybackWire.decode(command) } catch (_: Exception) { return 0 }
        if (decoded.kind != PlaybackWireIds.CREATE_CONFIGURED) return 0
        val intent = decoded.configured ?: return 0
        val runtime = synchronized(this) {
            val r = runtimes[runtimeToken] ?: return 0
            if (runtimeToken !in configuredAliases || r.pendingConfiguredFactories >= 256) return 0
            val handle = r.handles[playbackToken]?.takeIf { it.ownsRuntime(runtimeToken) } ?: return 0
            if (!handle.beginConfiguredFactory(decoded.id)) return 0
            r.pendingConfiguredFactories++
            r.configuredFactoriesByAlias[runtimeToken] = (r.configuredFactoriesByAlias[runtimeToken] ?: 0) + 1
            r
        }
        val request = RustConfiguredPlaybackRequest(intent.pcmMode, intent.pcmFlags, intent.digitalMode, intent.confirmation,
            intent.preservation, intent.fallbackMask, intent.iecEnabled, intent.iecCodecMask, intent.iecSelection,
            intent.iecSelectionCodecMask, intent.dsdIntent, intent.drmRoute, intent.drmBinding, intent.drmPcmFlags,
            java.util.Collections.unmodifiableList(intent.drmMimes.toList()))
        try {
            val host = runtime.context as? RustConfiguredPlaybackHost
            val binding = if (host != null) host.createRustConfiguredPlaybackBinding(request) else defaultRustConfiguredBinding(request) ?: return -1
            val token = bindConfigured(runtimeToken, playbackToken, binding, true)
            if (token != 0L) return token
            val shared = synchronized(this) { usedConfiguredBindings.contains(binding) }
            if (!shared) try { binding.close() } catch (error: Throwable) {
                synchronized(this) { runtime.orphanConfiguredBindings.add(binding); runtime.configuredOrphanOwners[binding] = runtimeToken }; rethrowFatal(error)
            }
            return 0
        } catch (error: Throwable) { rethrowFatal(error); return 0 }
        finally { synchronized(this) {
            runtime.handles[playbackToken]?.takeIf { it.ownsRuntime(runtimeToken) }?.finishConfiguredFactory()
            runtime.pendingConfiguredFactories--
            val left = (runtime.configuredFactoriesByAlias[runtimeToken] ?: 1) - 1
            if (left == 0) runtime.configuredFactoriesByAlias.remove(runtimeToken) else runtime.configuredFactoriesByAlias[runtimeToken] = left
        } }
    }
    @JvmStatic fun retryConfiguredBindingRetirement(runtimeToken: Long): Int {
        val pair = synchronized(this) {
            val runtime = runtimes[runtimeToken] ?: return PlaybackWireIds.STALE
            if (runtimeToken !in configuredAliases) return PlaybackWireIds.STALE
            val binding = runtime.orphanConfiguredBindings.firstOrNull { runtime.configuredOrphanOwners[it] == runtimeToken } ?: return PlaybackWireIds.DUPLICATE
            if (!runtime.configuredOrphanRetirements.add(binding)) return PlaybackWireIds.UNAVAILABLE
            runtime to binding
        }
        val (runtime, binding) = pair
        val retired = try { binding.close(); true } catch (error: Throwable) { rethrowFatal(error); false }
        synchronized(this) { runtime.configuredOrphanRetirements.remove(binding); if (retired) { runtime.orphanConfiguredBindings.remove(binding); runtime.configuredOrphanOwners.remove(binding) } }
        return if (retired) PlaybackWireIds.ACK else PlaybackWireIds.UNAVAILABLE
    }
    /** Reserved lane remains unavailable until configured retirement and controls are complete. */
    @JvmStatic fun configuredCapabilities(runtimeToken: Long): ByteArray =
        "{\"schemaVersion\":1,\"configured\":false,\"standard\":false,\"selectedUsb\":false,\"digital\":false,\"iec\":false,\"dsd\":false,\"drm\":false,\"controls\":false,\"codecs\":{\"AC3\":\"unavailable\",\"EAC3_BASE\":\"unavailable\"}}".toByteArray(Charsets.UTF_8)
    /** Bind a fresh host capability to exactly this reserved playback. */
    @JvmStatic fun registerPlatformDrm(runtimeToken: Long, playbackToken: Long): Long {
        val pair = synchronized(this) {
            val runtime = runtimes[runtimeToken] ?: return 0
            val handle = runtime.handles[playbackToken]?.takeIf { it.ownsRuntime(runtimeToken) } ?: return 0
            if (runtime.pendingDrmRegistrations >= 256) return 0
            runtime.pendingDrmRegistrations++
            runtime to handle
        }
        val (runtime, handle) = pair
        val host = runtime.context as? RustPlatformDrmHost
        if (host == null) { synchronized(this) { runtime.pendingDrmRegistrations-- }; return 0 }
        val binding = try { host.createRustPlatformDrmBinding() } catch (error: Throwable) {
            synchronized(this) { runtime.pendingDrmRegistrations-- }; rethrowFatal(error); return 0
        }
        var shared = false
        val id = synchronized(this) {
            if (runtimes[runtimeToken] !== runtime || runtime.handles[playbackToken] !== handle) 0L
            else if (runtime.drmBindings.containsKey(binding) || runtime.orphanDrmBindings.contains(binding)) { shared = true; 0L }
            else {
                val candidate = allocate()
                if (candidate != 0L && handle.bindPlatformDrm(candidate, binding)) {
                    runtime.drmBindings[binding] = playbackToken; candidate
                } else 0L
            }
        }
        if (id == 0L && !shared) try { binding.retire() } catch (error: Throwable) {
            synchronized(this) { runtime.orphanDrmBindings.add(binding) }; rethrowFatal(error)
        }
        synchronized(this) { runtime.pendingDrmRegistrations-- }
        return id
    }
    /** Retry host retirement of a rejected, never-adopted binding. */
    @JvmStatic fun retryPlatformDrmRetirement(runtimeToken: Long): Int {
        val pair = synchronized(this) {
            val runtime = runtimes[runtimeToken] ?: return PlaybackWireIds.STALE
            val binding = runtime.orphanDrmBindings.firstOrNull() ?: return PlaybackWireIds.DUPLICATE
            if (!runtime.orphanRetirements.add(binding)) return PlaybackWireIds.UNAVAILABLE
            runtime to binding
        }
        val (runtime, binding) = pair
        val retired = try { binding.retire(); true } catch (error: Throwable) { rethrowFatal(error); false }
        synchronized(this) { runtime.orphanRetirements.remove(binding); if (retired) runtime.orphanDrmBindings.remove(binding) }
        return if (retired) PlaybackWireIds.ACK else PlaybackWireIds.UNAVAILABLE
    }
    private fun reserve(runtimeToken: Long, createCommandId: Long, minor: Int): Long {
        val runtime = runtimes[runtimeToken] ?: return 0
        if ((minor == 6) != (runtimeToken in configuredAliases)) return 0
        if (minor != 6 && runtime.legacyAttachments <= 0) return 0
        if (createCommandId <= 0) return 0
        if (runtime.handles.size >= 256) return 0
        val id = allocate(); if (id == 0L) return 0
        runtime.handles[id] = RustPlaybackHandle(runtimeToken, id, createCommandId, runtime.context, runtime.handler, minor, runtime.customization, runtime.sourceHost)
        return id
    }
    private fun handle(runtime: Long, player: Long): RustPlaybackHandle? = synchronized(this) { runtimes[runtime]?.handles?.get(player)?.takeIf { it.ownsRuntime(runtime) } }
    @JvmStatic fun submit(runtimeToken: Long, playbackToken: Long, command: ByteArray): Int =
        handle(runtimeToken, playbackToken)?.submit(command) ?: PlaybackWireIds.STALE
    @JvmStatic fun requestClose(runtimeToken: Long, playbackToken: Long): Int {
        val h = handle(runtimeToken, playbackToken) ?: return PlaybackWireIds.STALE
        val result = h.close()
        if (h.isEmptyAborted()) {
            val binding = h.drmBindingIdentity()
            val configured = h.configuredBindingIdentity()
            if (!h.retireDrmBinding() || !h.retireConfiguredBinding()) return PlaybackWireIds.UNAVAILABLE
            synchronized(this) { runtimes[runtimeToken]?.let { it.handles.remove(playbackToken, h); if (binding != null) it.drmBindings.remove(binding); if (configured != null) it.configuredBindings.remove(configured) } }
        }
        return result
    }
    @JvmStatic fun abortPlayback(runtimeToken: Long, playbackToken: Long, code: Int): Int {
        val h = handle(runtimeToken, playbackToken) ?: return PlaybackWireIds.STALE
        val result = h.abort()
        if (h.isEmptyAborted()) {
            val binding = h.drmBindingIdentity()
            val configured = h.configuredBindingIdentity()
            if (!h.retireDrmBinding() || !h.retireConfiguredBinding()) return PlaybackWireIds.UNAVAILABLE
            synchronized(this) { runtimes[runtimeToken]?.let { it.handles.remove(playbackToken, h); if (binding != null) it.drmBindings.remove(binding); if (configured != null) it.configuredBindings.remove(configured) } }
            return PlaybackWireIds.EMPTY_ABORTED
        }
        return result
    }
    @JvmStatic fun disposePlayback(runtimeToken: Long, playbackToken: Long, closeSequence: Long, cleanupSequence: Long): Int {
        val handle = synchronized(this) {
        val runtime = runtimes[runtimeToken] ?: return PlaybackWireIds.STALE
        val handle = runtime.handles[playbackToken]?.takeIf { it.ownsRuntime(runtimeToken) } ?: return if (runtime.retired[playbackToken] == (closeSequence to cleanupSequence)) PlaybackWireIds.DUPLICATE else PlaybackWireIds.STALE
        handle
        }
        val binding = handle.drmBindingIdentity()
        val configured = handle.configuredBindingIdentity()
        val configuredLease = handle.configuredLeaseIdentity()
        if (!handle.canDisposeAfterCleanup(closeSequence, cleanupSequence) || !handle.retireDrmBinding() || !handle.retireConfiguredBinding()) return PlaybackWireIds.UNAVAILABLE
        synchronized(this) {
        val runtime = runtimes[runtimeToken] ?: return PlaybackWireIds.STALE
        if (runtime.handles[playbackToken] !== handle) return PlaybackWireIds.STALE
        if (!handle.disposeAfterCleanup(closeSequence, cleanupSequence)) return PlaybackWireIds.UNAVAILABLE
        runtime.handles.remove(playbackToken)
        if (binding != null) runtime.drmBindings.remove(binding)
        if (configured != null) runtime.configuredBindings.remove(configured)
        if (configuredLease != null) runtime.configuredLeases.remove(configuredLease)
        runtime.retired[playbackToken] = closeSequence to cleanupSequence
        runtime.retiredWatermark = maxOf(runtime.retiredWatermark, playbackToken)
        while (runtime.retired.size > 256) runtime.retired.remove(runtime.retired.keys.first())
        }
        return PlaybackWireIds.ACK
    }
    @JvmStatic fun terminalReceipt(runtimeToken: Long, playbackToken: Long): ByteArray? = handle(runtimeToken, playbackToken)?.terminalReceipt()
    @JvmStatic fun cleanupReceipt(runtimeToken: Long, playbackToken: Long): ByteArray? = handle(runtimeToken, playbackToken)?.cleanupReceipt()
    @JvmStatic fun recordingRead(runtimeToken: Long, playbackToken: Long, maxBytes: Int): ByteArray? =
        if (maxBytes in 1..65536) handle(runtimeToken, playbackToken)?.recordingRead(maxBytes) else null
    @JvmStatic fun recordingRetire(runtimeToken: Long, playbackToken: Long): Int =
        handle(runtimeToken, playbackToken)?.recordingRetire() ?: PlaybackWireIds.STALE
    private class Runtime(val context: Context, val handler: Handler, val customization: RuntimeBuilderCustomization?, var sourceHost: RustStandardSourceHost?) {
        var attachments = 1
        var legacyAttachments = 0
        val handles = mutableMapOf<Long, RustPlaybackHandle>()
        val drmBindings = java.util.IdentityHashMap<RustPlatformDrmBinding, Long>()
        val configuredBindings = java.util.IdentityHashMap<RustConfiguredPlaybackBinding, Long>()
        val configuredLeases = java.util.IdentityHashMap<ConfiguredPlaybackHostLease, Long>()
        val orphanDrmBindings = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<RustPlatformDrmBinding, Boolean>())
        val orphanRetirements = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<RustPlatformDrmBinding, Boolean>())
        var pendingDrmRegistrations = 0
        var pendingConfiguredFactories = 0
        val configuredFactoriesByAlias = mutableMapOf<Long, Int>()
        val configuredOrphanOwners = java.util.IdentityHashMap<RustConfiguredPlaybackBinding, Long>()
        val orphanConfiguredBindings = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<RustConfiguredPlaybackBinding, Boolean>())
        val configuredOrphanRetirements = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<RustConfiguredPlaybackBinding, Boolean>())
        val retired = linkedMapOf<Long, Pair<Long, Long>>()
        var retiredWatermark = 0L
    }
}
