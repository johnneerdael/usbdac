package dev.usbdac.player.runtime

import android.content.Context
import android.net.Uri
import android.os.Handler
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import dev.usbdac.player.UsbDacPlayback
import dev.usbdac.player.UsbDacPlayer
import dev.usbdac.formats.essential.EssentialFormats
import dev.usbdac.player.standard.StandardFormats
import dev.usbdac.player.standard.StandardPlayback
import dev.usbdac.player.standard.StandardPlaybackConfiguration
import dev.usbdac.player.standard.StandardPcmOutput
import dev.usbdac.player.standard.ConfiguredDsdInput
import dev.usbdac.player.standard.freeze
import dev.usbdac.formats.archive.dsd.DsdPlaybackPolicy
import dev.usbdac.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/** A reserved terminal record is independent of the bounded normal command path. */
internal class RustPlaybackHandle(
    private val runtime: Long, private val token: Long, private val createId: Long,
    private val context: Context, private val handler: Handler, private val wireMinor: Int = 0,
    private val customization: RuntimeBuilderCustomization? = null,
    private val sourceHost: RustStandardSourceHost? = null,
) : dev.usbdac.player.PlaybackCommandRetirementAuthority {
    private var preparedPlaybackThread: android.os.HandlerThread? = null
    private val prebuild = if (wireMinor >= 4) dev.usbdac.player.PlaybackPrebuildRetirement.create() else null
    private var prebuildSealed = false
    private var bootstrapStopped = false
    private var builderAttempted = false
    @Synchronized override fun readyPlaybackThread(): android.os.HandlerThread =
        checkNotNull(preparedPlaybackThread) { "playback Looper has not been initialized" }
    private var commandTicket: dev.usbdac.player.PlaybackRetirementTicket? = null
    @Synchronized override fun bindCommandTicket(ticket: dev.usbdac.player.PlaybackRetirementTicket) {
        check(commandTicket == null); commandTicket = ticket
    }
    @Synchronized override fun closeCommandAdmission() {
        val ticket = commandTicket ?: return
        ticket.releaseRequested()
        if (state == State.CLOSING && pending == 0) ticket.quiescent()
        else ticket.unknown("command queue did not reach its closing barrier")
    }
    private enum class State { RESERVED, BUILD_QUEUED, BUILT, CLOSING, RETIRED, EMPTY_ABORTED }
    private var state = State.RESERVED
    private var pending = 0
    private var sequence = 0L
    private var lastCommand = 0L
    private var player: UsbDacPlayback? = null
    private var configuredToken = 0L
    private var configuredBinding: RustConfiguredPlaybackBinding? = null
    private var configuredRegisteredIdentity: RustConfiguredPlaybackBinding? = null
    private var configuredCleanupScheduled = false
    private var configuredCleanupAttempts = 0
    private var configuredConfiguration: StandardPlaybackConfiguration? = null
    private var configuredLease: ConfiguredPlaybackHostLease? = null
    private var configuredRegisteredLease: ConfiguredPlaybackHostLease? = null
    private var configuredRegisteredDrm: RustPlatformDrmBinding? = null
    private var configuredLeaseClaimRejected = false
    private var configuredRetiring = false
    private var configuredFactoryPending = false
    @Synchronized fun bindConfigured(id: Long, binding: RustConfiguredPlaybackBinding, config: StandardPlaybackConfiguration, fromFactory: Boolean): Boolean {
        if (wireMinor != 6 || state != State.RESERVED || configuredBinding != null || id <= 0 || configuredFactoryPending != fromFactory) return false
        configuredToken = id; configuredBinding = binding; configuredRegisteredIdentity = binding; configuredConfiguration = config
        retirement.requireConfigured(); return true
    }
    @Synchronized fun beginConfiguredFactory(id: Long): Boolean {
        if (wireMinor != 6 || createId != id || state != State.RESERVED || configuredBinding != null || configuredFactoryPending) return false
        configuredFactoryPending = true; return true
    }
    @Synchronized fun finishConfiguredFactory() { configuredFactoryPending = false }
    @Synchronized fun configuredBindingIdentity(): RustConfiguredPlaybackBinding? = configuredRegisteredIdentity
    @Synchronized fun configuredLeaseIdentity(): ConfiguredPlaybackHostLease? = configuredRegisteredLease
    fun retireConfiguredBinding(): Boolean {
        synchronized(this) { if (configuredRetiring || configuredLeaseClaimRejected) return false; configuredRetiring = true }
        try {
            val lease = synchronized(this) { configuredLease }
            if (lease != null) {
                try { lease.close() } catch (error: Throwable) { rethrowFatal(error); return false }
                synchronized(this) { if (configuredLease === lease) configuredLease = null }
            }
            val binding = synchronized(this) { configuredBinding } ?: return true
            try { binding.close() } catch (error: Throwable) { rethrowFatal(error); return false }
            synchronized(this) { if (configuredBinding === binding) { configuredBinding = null; configuredConfiguration = null; configuredToken = 0 } }
            return true
        } finally { synchronized(this) { configuredRetiring = false } }
    }
    private var drmToken = 0L
    private var drmBinding: RustPlatformDrmBinding? = null
    @Synchronized fun bindPlatformDrm(id: Long, binding: RustPlatformDrmBinding): Boolean {
        if (wireMinor < 5 || state != State.RESERVED || drmBinding != null || id <= 0) return false
        drmToken = id; drmBinding = binding; return true
    }
    @Synchronized fun retireDrmBinding(): Boolean {
        if (configuredRegisteredIdentity != null) { drmBinding = null; drmToken = 0; return true }
        val binding = drmBinding ?: return true
        try { binding.retire() } catch (error: Throwable) { rethrowFatal(error); return false }
        drmBinding = null; drmToken = 0
        return true
    }
    @Synchronized fun drmBindingIdentity(): RustPlatformDrmBinding? = configuredRegisteredDrm ?: drmBinding
    @Synchronized fun canDisposeAfterCleanup(expectedClose: Long, expectedCleanup: Long): Boolean =
        state == State.RETIRED && terminal != null && cleanup != null && closeSequence == expectedClose && cleanupSequence == expectedCleanup && recording == null
    private var recording: RecordingOutput? = null
    private var selectedMode = false
    private var dsdMode = false
    private var platformDrmMode = false
    private var configuredMode = false
    private val pendingControls = linkedMapOf<Long, PlaybackCommand>()
    private var iecRevocationRevision = 0L
    private var previousSelectedDrmVisit: dev.usbdac.player.PlatformDrmSelectedVisit? = null
    private var admissionPreviouslyPermitted = false
    private var committedForItem = false
    private var itemCommitBaseline = 0L
    private var noCompatibleReported = false
    private var selectedScope: CoroutineScope? = null
    private var configuredSignalScope: CoroutineScope? = null
    private var retirementScope: CoroutineScope? = null
    private var closeSequence = 0L
    private var cleanupSequence = 0L
    private var cleanupRetryCount = 0
    private var disposed = false
    private val retirement = RuntimeRetirementReceipt()
    private var terminal: ByteArray? = null
    private var cleanup: ByteArray? = null
    private fun nextSequence(): Long { check(sequence < Long.MAX_VALUE); return ++sequence }
    fun ownsRuntime(runtimeToken: Long): Boolean = runtime == runtimeToken
    @Synchronized fun isEmptyAborted() = state == State.EMPTY_ABORTED
    @Synchronized fun terminalReceipt() = terminal?.clone()
    @Synchronized fun cleanupReceipt() = cleanup?.clone()
    fun recordingRead(maxBytes: Int): ByteArray? = synchronized(this) { recording?.read(maxBytes) }
    @Synchronized fun recordingRetire(): Int {
        if (state != State.RETIRED || !retirement.outputDispositionMayBeChecked()) return PlaybackWireIds.UNAVAILABLE
        val output = recording ?: return PlaybackWireIds.DUPLICATE
        if (!output.canDispose()) return PlaybackWireIds.UNAVAILABLE
        output.markPayloadRetired()
        recording = null
        return PlaybackWireIds.ACK
    }

    fun submit(bytes: ByteArray): Int {
        val cmd = try { PlaybackWire.decode(bytes) } catch (_: Exception) { return PlaybackWireIds.INVALID }
        synchronized(this) {
            if (state == State.RESERVED && !PlaybackWire.allowsCreate(cmd.kind, wireMinor)) return PlaybackWireIds.INVALID
            if (cmd.kind == PlaybackWireIds.SET_TYPED_SOURCE && wireMinor < 2) return PlaybackWireIds.INVALID
            if (cmd.kind in PlaybackWireIds.SET_PLAYER_GAIN..PlaybackWireIds.SET_DEVICE_MUTE && (wireMinor != 6 || !configuredMode)) return PlaybackWireIds.INVALID
            if (cmd.kind == PlaybackWireIds.REVOKE_CUSTOM_IEC && (wireMinor != 6 || !configuredMode || cmd.value <= iecRevocationRevision)) return PlaybackWireIds.INVALID
            if (cmd.id <= lastCommand) return PlaybackWireIds.INVALID
            if (state == State.RESERVED) {
                if (cmd.kind !in listOf(PlaybackWireIds.CREATE, PlaybackWireIds.CREATE_SELECTED, PlaybackWireIds.CREATE_STANDARD, PlaybackWireIds.CREATE_DSD_STANDARD, PlaybackWireIds.CREATE_PLATFORM_DRM, PlaybackWireIds.CREATE_CONFIGURED) || cmd.id != createId) return PlaybackWireIds.NOT_BUILT
                if (cmd.kind == PlaybackWireIds.CREATE_PLATFORM_DRM && cmd.hostToken != drmToken) return PlaybackWireIds.INVALID
                if (cmd.kind == PlaybackWireIds.CREATE_CONFIGURED && (wireMinor != 6 || cmd.hostToken != configuredToken || configuredBinding == null)) return PlaybackWireIds.INVALID
                state = State.BUILD_QUEUED
            } else if (state != State.BUILT) return PlaybackWireIds.NOT_BUILT
            else if (cmd.kind in listOf(PlaybackWireIds.CREATE, PlaybackWireIds.CREATE_SELECTED, PlaybackWireIds.CREATE_STANDARD, PlaybackWireIds.CREATE_DSD_STANDARD, PlaybackWireIds.CREATE_PLATFORM_DRM, PlaybackWireIds.CREATE_CONFIGURED)) return PlaybackWireIds.INVALID
            if (pending >= PlaybackWireIds.MAX_COMMANDS) return PlaybackWireIds.OVERFLOW
            pending++; lastCommand = cmd.id
            val creating = cmd.kind in listOf(PlaybackWireIds.CREATE, PlaybackWireIds.CREATE_SELECTED, PlaybackWireIds.CREATE_STANDARD, PlaybackWireIds.CREATE_DSD_STANDARD, PlaybackWireIds.CREATE_PLATFORM_DRM, PlaybackWireIds.CREATE_CONFIGURED)
            val posted = if (creating && wireMinor >= 4) preparePlaybackLooper(cmd) else handler.post { execute(cmd) }
            if (!posted) {
                pending--
                if (creating) state = State.RESERVED
                return PlaybackWireIds.UNAVAILABLE
            }
            if (cmd.kind == PlaybackWireIds.REVOKE_CUSTOM_IEC) iecRevocationRevision = cmd.value
        }
        return PlaybackWireIds.ACK
    }
    private fun preparePlaybackLooper(cmd: PlaybackCommand): Boolean = try {
        playbackBootstrap.execute {
            val mayStart = synchronized(this) {
                if (state != State.BUILD_QUEUED) {
                    if (pending > 0) pending--
                    prebuild?.noThreadCreated()
                    if (pending == 0 && prebuildSealed) prebuild?.commandFinished()
                    false
                } else true
            }
            if (!mayStart) return@execute
            val thread = android.os.HandlerThread("usbdac-playback-retirement", android.os.Process.THREAD_PRIORITY_AUDIO)
            try {
                thread.start()
                checkNotNull(thread.looper) // Wait only on this background bootstrap worker.
                val accepted = synchronized(this) {
                    if (state != State.BUILD_QUEUED) false else { preparedPlaybackThread = thread; true }
                }
                if (!accepted) {
                    thread.quitSafely()
                    try { thread.join(); synchronized(this) { bootstrapStopped = true; if (prebuildSealed) prebuild?.threadStopped() } }
                    catch (_: InterruptedException) { Thread.currentThread().interrupt(); prebuild?.threadUnknown("bootstrap join interrupted") }
                    synchronized(this) { if (pending > 0) pending--; if (pending == 0 && prebuildSealed) prebuild?.commandFinished() }
                    return@execute
                }
                if (!handler.post { execute(cmd) }) {
                    thread.quitSafely()
                    var stopped = false
                    try { thread.join(); stopped = !thread.isAlive } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
                    var bind = false
                    val proof = prebuild
                    synchronized(this) {
                        if (pending > 0) pending--
                        if (state == State.BUILD_QUEUED) state = State.CLOSING
                        preparedPlaybackThread = null
                        bootstrapStopped = stopped
                        if (proof != null && !builderAttempted) {
                            if (!prebuildSealed) { prebuildSealed = true; proof.closeAdmission(); bind = true }
                            if (pending == 0) proof.commandFinished()
                            if (stopped) proof.threadStopped() else proof.threadUnknown("bootstrap post failure thread unresolved")
                        }
                    }
                    if (bind && proof != null) { retirement.bind(proof.snapshots); observeRetirement(proof.snapshots) }
                    retirement.releaseReturned()
                    publishTerminal(retirement.terminalOutcome())
                }
            } catch (error: Throwable) {
                rethrowFatal(error)
                val neverStarted = thread.state == Thread.State.NEW
                thread.quitSafely()
                var stopped = neverStarted
                if (!neverStarted) try { thread.join(); stopped = !thread.isAlive }
                    catch (_: InterruptedException) { Thread.currentThread().interrupt() }
                var bind = false
                val proof = prebuild
                synchronized(this) {
                    if (pending > 0) pending--
                    if (state == State.BUILD_QUEUED) state = State.CLOSING
                    preparedPlaybackThread = null; bootstrapStopped = stopped && !neverStarted
                    if (proof != null && !builderAttempted) {
                        if (!prebuildSealed) { prebuildSealed = true; proof.closeAdmission(); bind = true }
                        if (pending == 0) proof.commandFinished()
                        when { neverStarted -> proof.noThreadCreated(); stopped -> proof.threadStopped(); else -> proof.threadUnknown("bootstrap startup disposition unresolved") }
                    }
                }
                if (bind && proof != null) { retirement.bind(proof.snapshots); observeRetirement(proof.snapshots) }
                retirement.releaseReturned()
                publishTerminal(retirement.terminalOutcome())
            }
        }; true
    } catch (_: java.util.concurrent.RejectedExecutionException) { false }
    companion object {
        private val playbackBootstrap = java.util.concurrent.ThreadPoolExecutor(2, 2, 0, java.util.concurrent.TimeUnit.MILLISECONDS,
            java.util.concurrent.ArrayBlockingQueue(256), { task -> Thread(task, "usbdac-playback-bootstrap").apply { isDaemon = true } })
    }

    @Synchronized fun disposeAfterCleanup(expectedClose: Long, expectedCleanup: Long): Boolean {
        if (!canDisposeAfterCleanup(expectedClose, expectedCleanup) || drmBinding != null) return false
        disposed = true
        retirementScope?.cancel(); retirementScope = null
        configuredSignalScope?.cancel(); configuredSignalScope = null
        player = null; preparedPlaybackThread = null; cleanup = null; terminal = null; cleanupSequence = 0
        return true
    }
    fun abort(): Int {
        synchronized(this) {
            if (state == State.RESERVED) { state = State.EMPTY_ABORTED; return PlaybackWireIds.ACK }
        }
        return close()
    }
    fun close(): Int {
        var failedPost = false
        synchronized(this) {
            when (state) {
                State.EMPTY_ABORTED, State.RETIRED -> return PlaybackWireIds.DUPLICATE
                State.CLOSING -> return PlaybackWireIds.DUPLICATE
                State.RESERVED -> { state = State.EMPTY_ABORTED; return PlaybackWireIds.ACK }
                else -> state = State.CLOSING
            }
            if (!handler.post { retire() }) failedPost = true
        }
        // No release happened; retain the player and publish an unresolved outcome for readback.
        if (failedPost) { publishTerminal(PlaybackWireIds.UNRESOLVED); return PlaybackWireIds.UNAVAILABLE }
        return PlaybackWireIds.ACK
    }
    private fun execute(cmd: PlaybackCommand) {
        synchronized(this) {
            pending--
            if (state == State.CLOSING || state == State.RETIRED) {
                if (pending == 0 && prebuildSealed) prebuild?.commandFinished()
                return
            }
            if (cmd.kind in listOf(PlaybackWireIds.CREATE, PlaybackWireIds.CREATE_SELECTED, PlaybackWireIds.CREATE_STANDARD, PlaybackWireIds.CREATE_DSD_STANDARD, PlaybackWireIds.CREATE_PLATFORM_DRM, PlaybackWireIds.CREATE_CONFIGURED)) builderAttempted = true
        }
        try {
            if (cmd.kind in listOf(PlaybackWireIds.CREATE, PlaybackWireIds.CREATE_SELECTED, PlaybackWireIds.CREATE_STANDARD, PlaybackWireIds.CREATE_DSD_STANDARD, PlaybackWireIds.CREATE_PLATFORM_DRM, PlaybackWireIds.CREATE_CONFIGURED)) {
                val configured = cmd.kind == PlaybackWireIds.CREATE_CONFIGURED
                configuredMode = configured
                val platformDrm = cmd.kind == PlaybackWireIds.CREATE_PLATFORM_DRM
                platformDrmMode = platformDrm || configured
                val platformDirect = platformDrm && (cmd.value and 1L) != 0L
                val dsdStandard = cmd.kind == PlaybackWireIds.CREATE_DSD_STANDARD
                val standard = cmd.kind == PlaybackWireIds.CREATE_STANDARD || dsdStandard || platformDrm || configured
                dsdMode = dsdStandard
                selectedMode = cmd.kind == PlaybackWireIds.CREATE_SELECTED || (!platformDrm && !dsdStandard && standard && (cmd.value and 1L) != 0L) ||
                    (dsdStandard && (cmd.value and 8L) != 0L)
                val builder = UsbDacPlayer.Builder(context).setLooper(handler.looper)
                if (platformDrm) {
                    drmBinding?.provider?.let { builder.setDrmSessionManagerProvider(it) }
                    if (cmd.value and 1L != 0L) builder.setPlatformWidevinePcmPolicy(dev.usbdac.player.PlatformWidevinePcmPolicy(
                        securityPreference = if (cmd.value and 2L != 0L) dev.usbdac.player.PlatformWidevineSecurityPreference.PREFER_L3 else dev.usbdac.player.PlatformWidevineSecurityPreference.PLATFORM_DEFAULT,
                        allowFloatTo24 = cmd.value and 32L != 0L))
                }
                if (wireMinor >= 4) builder.setRetirementCommandAuthority(this)
                if (standard) sourceHost?.let { builder.setDataSourceFactory(it.createRustStandardDataSourceFactory()) }
                if (configured) {
                    val binding = checkNotNull(configuredBinding)
                    val frozen = checkNotNull(configuredConfiguration)
                    val lease = binding.bindToPlayer(token)
                    synchronized(this) { check(configuredLease == null); configuredLease = lease }
                    val actualDrm = lease.drmBinding
                    if (!RustPlaybackRuntime.claimConfiguredLease(runtime, token, lease, actualDrm)) {
                        synchronized(this) { configuredLeaseClaimRejected = true }
                        error("Configured lease or DRM binding already consumed")
                    }
                    synchronized(this) { configuredRegisteredLease = lease; configuredRegisteredDrm = actualDrm }
                    val intent = checkNotNull(cmd.configured)
                    require(intent.matchesConfiguration(frozen, actualDrm)) { "Configured binding does not match requested intent" }
                    val dsd = frozen.input.dsd
                    val expected = when (dsd) {
                        is ConfiguredDsdInput.Preserve -> RustDsdTransportIntent.PRESERVE to dsd.plan
                        is ConfiguredDsdInput.NativeOnly -> RustDsdTransportIntent.NATIVE_ONLY to dsd.plan
                        is ConfiguredDsdInput.DopOnly -> RustDsdTransportIntent.DOP_ONLY to dsd.plan
                        else -> null
                    }
                    if (expected != null) {
                        val host = context.applicationContext as? RustDsdTransportHost ?: error("DSD host unavailable")
                        require(host.createRustDsdTransportPlan(expected.first) === expected.second) { "DSD host plan changed" }
                    }
                    selectedMode = frozen.pcm is StandardPcmOutput.SelectedUsb
                    dsdMode = dsd !is ConfiguredDsdInput.StandardPcmDefault
                    drmBinding = actualDrm
                    StandardPlayback.configure(builder, frozen, binding.playbackHost)
                } else if (dsdStandard) {
                    val intentCode = cmd.value and 7L
                    if ((cmd.value and 8L) != 0L) builder.setSdkOutputPolicy(OutputPolicy(force = OutputKind.DIRECT_USB,
                        allowConversion = (cmd.value and 16L) != 0L, allowWidening = (cmd.value and 32L) != 0L,
                        dacConfig = DacConfig(requireHardwareVolume = (cmd.value and 64L) != 0L)))
                    else builder.setAndroidPcmOutput()
                    if (intentCode == 4L) {
                        // Explicit Rust authorization for the standard PCM conversion policy.
                        builder.setPlaybackExtension(StandardFormats(context))
                    } else {
                        val intent = when (intentCode) { 1L -> RustDsdTransportIntent.PRESERVE; 2L -> RustDsdTransportIntent.NATIVE_ONLY; 3L -> RustDsdTransportIntent.DOP_ONLY; else -> error("invalid DSD intent") }
                        val host = context.applicationContext as? RustDsdTransportHost ?: error("Application must bind the exact DSD DAC")
                        val plan = host.createRustDsdTransportPlan(intent)
                        require(when (intent) {
                            RustDsdTransportIntent.PRESERVE -> plan.policy == DsdPlaybackPolicy.Preserve
                            RustDsdTransportIntent.NATIVE_ONLY -> plan.policy == DsdPlaybackPolicy.NativeOnly
                            RustDsdTransportIntent.DOP_ONLY -> plan.policy == DsdPlaybackPolicy.DopOnly
                        }) { "Host DSD plan does not match Rust intent" }
                        builder.setPlaybackExtension(StandardFormats(context, dsdTransport = plan))
                    }
                } else if (selectedMode || platformDirect) {
                    val flags = if (platformDrm) cmd.value ushr 2 else if (standard) cmd.value ushr 1 else cmd.value
                    builder.setSdkOutputPolicy(OutputPolicy(force = OutputKind.DIRECT_USB,
                        allowConversion = (flags and 1L) != 0L, allowWidening = (flags and 2L) != 0L,
                        dacConfig = DacConfig(requireHardwareVolume = (flags and 4L) != 0L)))
                    builder.setPlaybackExtension(if (standard) StandardFormats(context) else EssentialFormats())
                    customization?.configure(builder)
                } else if (cmd.value == 1L) {
                    val output = RecordingOutput()
                    synchronized(this) { recording = output }
                    builder.setPcmOutputSource(output)
                } else {
                    builder.setAndroidPcmOutput()
                    if (standard) builder.setPlaybackExtension(StandardFormats(context))
                }
                val built = builder.build()
                retirement.bind(built.retirementSnapshot)
                if (wireMinor >= 4) observeRetirement(built.retirementSnapshot)
                synchronized(this) {
                    player = built
                    if (state == State.CLOSING) return
                    state = State.BUILT
                }
                if (configured) built.outputControls.setAsyncCompletionListener { revision, result ->
                    val pending = synchronized(this) { pendingControls.remove(revision) }
                    if (pending != null) emitControlResult(pending, result)
                }
                built.player.addListener(object : Player.Listener {
                    override fun onEvents(player: Player, events: Player.Events) {
                        if (!selectedMode || !checkOfferedAudio(player)) emitState(player)
                    }
                    override fun onPlayerError(error: PlaybackException) {
                        if (selectedMode) failSelected(error) else fail(error.errorCode.toLong())
                    }
                })
                emit(PlaybackWireIds.BUILT, cmd.id)
                if (selectedMode) observeSelected(built)
                if (platformDrmMode) observePlatformDrm(built)
                if (configured && wireMinor == PlaybackWireIds.CONFIGURED_MINOR) observeConfiguredSignal(built)
                if (dsdStandard || configured && dsdMode) { observeDsd(built); observeDsdConversion(built) }
            } else {
                val p = synchronized(this) { player }?.player ?: return
                if (cmd.kind == PlaybackWireIds.REVOKE_CUSTOM_IEC) {
                    if (configuredConfiguration?.customIec?.enabled == true) checkNotNull(synchronized(this) { player }).revokeIec()
                    return
                }
                if (cmd.kind in PlaybackWireIds.SET_PLAYER_GAIN..PlaybackWireIds.SET_DEVICE_MUTE) {
                    val controls = checkNotNull(synchronized(this) { player }).outputControls
                    if (synchronized(this) { pendingControls.size >= 64 }) { emitControlResult(cmd, dev.usbdac.player.PlayerControlResult.UNAVAILABLE); return }
                    val result = when (cmd.kind) {
                        PlaybackWireIds.SET_PLAYER_GAIN -> controls.setPlayerGain(cmd.value, cmd.controlValue.toFloat())
                        PlaybackWireIds.SET_PLAYER_MUTE -> controls.setPlayerMuted(cmd.value, cmd.controlMode == 1)
                        PlaybackWireIds.SET_DEVICE_LEVEL -> if (cmd.controlMode == 0) controls.setDeviceFraction(cmd.value, cmd.controlValue) else controls.setDeviceDb(cmd.value, cmd.controlValue)
                        else -> controls.setDeviceMuted(cmd.value, cmd.controlMode == 1)
                    }
                    if (result == dev.usbdac.player.PlayerControlResult.PENDING) synchronized(this) { pendingControls[cmd.value] = cmd }
                    else emitControlResult(cmd, result)
                    return
                }
                when (cmd.kind) {
                    PlaybackWireIds.SET_URI -> {
                        val uri = Uri.parse(cmd.text)
                        require(uri.scheme == "file" && uri.authority.isNullOrEmpty() && uri.path?.startsWith('/') == true && !cmd.text.orEmpty().contains('\u0000')) {
                            "First slice accepts local file URIs only"
                        }
                        if (requiresUsbPreflight() && !admitSelected()) return
                        val controller = synchronized(this) { player }?.outputController
                        itemCommitBaseline = controller?.outputCommitGeneration() ?: 0L
                        committedForItem = !dsdMode && controller?.selected?.value != null
                        noCompatibleReported = false
                        val item = MediaItem.fromUri(uri)
                        val configured = if (configuredMode) item else drmBinding?.configureMediaItem(item) ?: item
                        require(configured.localConfiguration?.uri == uri) { "DRM host changed source identity" }
                        resetPlatformDrmReport()
                        p.setMediaItem(configured)
                    }
                    PlaybackWireIds.SET_TYPED_SOURCE -> {
                        val text = checkNotNull(cmd.text)
                        val uri = Uri.parse(text)
                        require(!text.contains('\u0000'))
                        when (cmd.sourceKind) {
                            0 -> require(uri.scheme == "file" && uri.authority.isNullOrEmpty() && uri.path?.startsWith('/') == true)
                            1 -> require(uri.scheme == "content" && !uri.authority.isNullOrBlank())
                            2 -> require(uri.scheme in setOf("http", "https") && !uri.host.isNullOrBlank())
                            3 -> require(uri.scheme in setOf("rtsp", "rtspt") && !uri.host.isNullOrBlank())
                            else -> throw IllegalArgumentException("unsupported source kind")
                        }
                        if (requiresUsbPreflight() && !admitSelected()) return
                        val controller = synchronized(this) { player }?.outputController
                        itemCommitBaseline = controller?.outputCommitGeneration() ?: 0L
                        committedForItem = !dsdMode && controller?.selected?.value != null; noCompatibleReported = false
                        val mime = when (cmd.mediaHint) {
                            0 -> null; 1 -> MimeTypes.APPLICATION_M3U8; 2 -> MimeTypes.APPLICATION_MPD; 3 -> MimeTypes.APPLICATION_SS; 4 -> MimeTypes.APPLICATION_RTSP
                            else -> throw IllegalArgumentException("unsupported media hint")
                        }
                        val item = MediaItem.Builder().setUri(uri).setMimeType(mime).build()
                        val configured = if (configuredMode) item else drmBinding?.configureMediaItem(item) ?: item
                        require(configured.localConfiguration?.uri == uri) { "DRM host changed source identity" }
                        resetPlatformDrmReport()
                        p.setMediaItem(configured)
                    }
                    PlaybackWireIds.PREPARE -> { if (requiresUsbPreflight() && !admitSelected()) return; p.prepare() }
                    PlaybackWireIds.PLAY -> p.play()
                    PlaybackWireIds.PAUSE -> p.pause()
                    PlaybackWireIds.STOP -> p.stop()
                    PlaybackWireIds.SEEK_MS -> p.seekTo(cmd.value)
                }
                emitState(p)
            }
        } catch (error: Throwable) { rethrowFatal(error); if (selectedMode) failSelected(error) else fail(-1) }
    }
    /** The configured selector only reads current policy, route, binding, attachment and permission. */
    private fun admitSelected(): Boolean {
        val controller = synchronized(this) { player }?.outputController ?: return false
        val code = when (controller.directUsbAdmission()) {
            OutputSelector.DirectUsbAdmission.PERMITTED_CANDIDATE -> { admissionPreviouslyPermitted = true; return true }
            OutputSelector.DirectUsbAdmission.PERMISSION_REQUIRED -> 1L
            OutputSelector.DirectUsbAdmission.NO_ELIGIBLE_ATTACHMENT -> if (admissionPreviouslyPermitted) 2L else 4L
            OutputSelector.DirectUsbAdmission.POLICY_OR_ROUTE_BLOCKED -> 6L
        }
        emit(PlaybackWireIds.OUTPUT_ERROR, code); close(); return false
    }
    private fun requiresUsbPreflight(): Boolean = selectedMode && !dsdMode &&
        (!configuredMode || ((configuredConfiguration?.pcm as? StandardPcmOutput.SelectedUsb)?.policy?.force == OutputKind.DIRECT_USB &&
            configuredConfiguration?.digital !is dev.usbdac.player.standard.StandardDigitalPolicy.AndroidEncoded))

    private fun checkOfferedAudio(player: Player): Boolean {
        if (noCompatibleReported) return true
        val tracks = player.currentTracks
        // Selection is authoritative only after Media3 selects a track. A configured
        // digital occurrence owns its output and must not be judged by USB state.
        val periodIndex = player.currentPeriodIndex
        val periodUid = if (periodIndex in 0 until player.currentTimeline.periodCount) player.currentTimeline.getUidOfPeriod(periodIndex) else null
        if (configuredMode && periodUid != null && synchronized(this) { this.player }?.isConfiguredEncodedLegActiveForPeriod(periodUid) == true) return false
        if (dsdMode) {
            val audio = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
            if (audio.isEmpty()) return false
            val offered = audio.flatMap { group -> (0 until group.length).map { group.getTrackFormat(it).sampleMimeType } }
            if (offered.isEmpty() || offered.any { it == dev.usbdac.media3.ORIGINAL_DSD_MIME } || offered.any { it == null }) return false
        }
        val controller = synchronized(this) { this.player }?.outputController ?: return false
        val committed = committedForItem || (!dsdMode && controller.selected.value != null) || controller.outputCommitGeneration() != itemCommitBaseline
        if (!SelectedAudioVerdict.noCompatibleTrack(selectedMode,
                player.playbackState in listOf(Player.STATE_READY, Player.STATE_ENDED), player.currentMediaItem != null,
                player.playerError != null, tracks.groups.any { it.type == C.TRACK_TYPE_AUDIO },
                tracks.isTypeSelected(C.TRACK_TYPE_AUDIO), committed)) return false
        noCompatibleReported = true
        emit(PlaybackWireIds.OUTPUT_ERROR, 5L)
        close()
        return true
    }
    private fun failSelected(error: Throwable) {
        val dac = generateSequence(error) { it.cause }.filterIsInstance<DacException>().firstOrNull()
        val code = when (dac?.code) {
            DacErrorCode.PERMISSION_DENIED -> 1L
            DacErrorCode.DEVICE_LOST -> 2L
            DacErrorCode.UNSUPPORTED, DacErrorCode.IMPLICIT_FEEDBACK_UNSUPPORTED -> 3L
            DacErrorCode.PLATFORM_UNSUPPORTED, DacErrorCode.OPEN_FAILED, DacErrorCode.BUSY, DacErrorCode.CLAIM -> 4L
            else -> null
        }
        if (code == null) {
            fail((error as? PlaybackException)?.errorCode?.toLong() ?: -1L)
            return
        }
        emit(PlaybackWireIds.OUTPUT_ERROR, code)
        close()
    }
    private fun resetPlatformDrmReport() {
        if (!platformDrmMode) return
        // StateFlow can conflate a null transition; a new selected revision is required.
        previousSelectedDrmVisit = player?.selectedPlatformDrmVisit?.value
        emitPlatformDrm(JSONObject().put("active", false))
        if (wireMinor == 6 && configuredMode) emitPlatformDrmDetail(JSONObject().put("schemaVersion", 1).put("active", false))
    }
    private fun observePlatformDrm(playback: UsbDacPlayback) {
        val scope = selectedScope ?: CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).also { selectedScope = it }
        scope.launch {
            var last: JSONObject? = null
            var lastDetail: String? = null
            var lastFailure: dev.usbdac.player.PlatformRestartFailure? = null
            combine(playback.selectedPlatformDrmVisit, playback.signalPath) { selected, path -> selected to path }.collect { (selected, path) ->
                val restartFailure = path.platformRestartFailure
                if (restartFailure != null && restartFailure !== lastFailure) {
                    lastFailure = restartFailure
                    val code = (restartFailure.originalCause as? PlaybackException)?.errorCode?.toLong() ?: -1L
                    val reason = when (restartFailure.reason) {
                        dev.usbdac.player.PlatformRestartFailure.Reason.OUTPUT_RETIREMENT_UNAVAILABLE -> 1L
                        dev.usbdac.player.PlatformRestartFailure.Reason.OUTPUT_RETIREMENT_DEADLINE -> 2L
                        dev.usbdac.player.PlatformRestartFailure.Reason.STOP_DISPATCH_UNAVAILABLE -> 3L
                        dev.usbdac.player.PlatformRestartFailure.Reason.RESOURCE_RETIREMENT_UNAVAILABLE -> 4L
                        dev.usbdac.player.PlatformRestartFailure.Reason.DECODER_RETIREMENT_FAILED -> 5L
                        dev.usbdac.player.PlatformRestartFailure.Reason.RETIREMENT_DEADLINE -> 6L
                        dev.usbdac.player.PlatformRestartFailure.Reason.REBUILD_UNAVAILABLE -> 7L
                        dev.usbdac.player.PlatformRestartFailure.Reason.TRACK_RESTORATION_UNAVAILABLE -> 8L
                        dev.usbdac.player.PlatformRestartFailure.Reason.SOURCE_CONTINUATION_UNAVAILABLE -> 10L
                        dev.usbdac.player.PlatformRestartFailure.Reason.OTHER -> 9L
                    }
                    emit(PlaybackWireIds.PLATFORM_RESTART_FAILURE, reason, code)
                } else if (restartFailure == null) lastFailure = null
                val report = path.platformDrm
                if (report != null && (report.acceptedDirectFrames < 0 || (report.unplayedDirectFrames ?: 0) < 0 || report.occurrenceId <= 0 || report.selectionRevision <= 0)) return@collect
                val previous = previousSelectedDrmVisit
                if (selected != null && selected != previous) previousSelectedDrmVisit = null
                val value = if (selected == null || selected == previous || report == null || report.occurrenceId != selected.occurrenceId || report.selectionRevision != selected.selectionRevision) JSONObject().put("active", false) else {
                    val scheme = when (report.scheme.lowercase()) {
                        "widevine", "edef8ba9-79d6-4ace-a3c8-27dcd51d21ed" -> "widevine"
                        else -> "other"
                    }
                    val mime = report.mimeType?.takeIf { it.length in 1..96 && it.all { c -> c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c in "/.+_-" } }
                    val reason = report.fallbackReason?.let { when (it) {
                        "secure_decoder_required", "session_unavailable", "direct_format_unsupported", "direct_open_failed", "direct_write_failed", "usb_detached", "route_unavailable" -> it
                        else -> "other"
                    } }
                    val decoder = report.decoderName?.takeIf { it.length in 1..128 && it.all { c -> c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c in "._-" } }
                    JSONObject().put("active", true).put("occurrence", report.occurrenceId).put("revision", report.selectionRevision).put("scheme", scheme).put("mime", mime ?: JSONObject.NULL)
                        .put("trust", report.trust.name).put("output", report.output.name)
                        .put("accepted_direct_frames", report.acceptedDirectFrames)
                        .put("fallback_reason", reason ?: JSONObject.NULL)
                        .put("decoder", decoder ?: JSONObject.NULL)
                        .put("pcm_encoding", report.pcmEncoding?.takeIf { it > 0 } ?: JSONObject.NULL)
                        .put("pcm_rate", report.pcmRate?.takeIf { it in 1..768000 } ?: JSONObject.NULL)
                        .put("pcm_channels", report.pcmChannels?.takeIf { it in 1..32 } ?: JSONObject.NULL)
                        .put("hand_back", report.handBack?.let { if (it in setOf("pending", "released", "detached", "failed")) it else "other" } ?: JSONObject.NULL)
                        .put("android_route", report.observedAndroidRoute?.let { if (it in setOf("same_usb", "other", "unknown")) it else "other" } ?: JSONObject.NULL)
                        .put("volume_continuity", report.volumeContinuity?.let { if (it in setOf("retained_hardware", "limited_hardware_gain", "best_effort_other_route", "unknown")) it else "other" } ?: JSONObject.NULL)
                }
                if (last?.toString() != value.toString()) { last = value; emitPlatformDrm(value) }
                if (wireMinor == 6 && configuredMode && value.optBoolean("active") && report != null) {
                    val reason = report.fallbackReason?.let { when (it) {
                        "secure_decoder_required", "session_unavailable", "direct_format_unsupported", "direct_open_failed", "direct_write_failed", "usb_detached", "route_unavailable", "direct_gain_unavailable", "direct_gain_discontinuity", "direct_gain_discontinuity_unknown", "direct_gain_discontinuity_mute_unknown", "handback_close_failed", "handoff_mute_unknown" -> it
                        else -> "unknown"
                    } }
                    fun detail(leg: Long?, unplayed: Long?) = JSONObject().put("schemaVersion", 1).put("active", true)
                        .put("occurrence", report.occurrenceId).put("selectionRevision", report.selectionRevision)
                        .put("visitRevision", JSONObject.NULL).put("physicalLegRevision", leg ?: JSONObject.NULL)
                        .put("reasonCode", reason ?: JSONObject.NULL).put("unplayedDirectFrames", unplayed ?: JSONObject.NULL)
                        .put("positionContinuity", JSONObject.NULL)
                    val lossOnCurrent = report.unplayedDirectLegRevision != null && report.unplayedDirectLegRevision == report.physicalLegRevision
                    val currentDetail = detail(report.physicalLegRevision, if (lossOnCurrent) report.unplayedDirectFrames else null)
                    val lossDetail = if (report.unplayedDirectFrames != null && !lossOnCurrent)
                        detail(report.unplayedDirectLegRevision, report.unplayedDirectFrames) else null
                    val combined = "${lossDetail ?: ""}|$currentDetail"
                    if (lastDetail != combined) {
                        lastDetail = combined
                        if (lossDetail != null) emitPlatformDrmDetail(lossDetail)
                        if (lossDetail == null || report.physicalLegRevision != null || report.unplayedDirectLegRevision != null)
                            emitPlatformDrmDetail(currentDetail)
                    }
                }
            }
        }
    }
    private var configuredSignalSent = 0L
    private fun observeConfiguredSignal(playback: UsbDacPlayback) {
        val scope = configuredSignalScope ?: CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).also { configuredSignalScope = it }
        scope.launch { playback.configuredSignalEvents.collect { emitConfiguredSignal(it) } }
        scope.launch { playback.configuredSignalOverflow.collect { if (it) { android.util.Log.e("UsbDacRuntime", "Configured signal boundary queue overflow"); close() } } }
    }
    private fun emitConfiguredSignal(snapshot: dev.usbdac.player.ConfiguredSignalSnapshot) {
        val body = try { dev.usbdac.player.ConfiguredSignalJson.bounded(snapshot).second }
        catch (failure: RuntimeException) { android.util.Log.w("UsbDacRuntime", "Configured signal encoding unavailable", failure); return }
        val data = synchronized(this) {
            if ((state !in setOf(State.BUILT, State.CLOSING) && !(state == State.RETIRED && snapshot.terminal)) || wireMinor != PlaybackWireIds.CONFIGURED_MINOR || !configuredMode ||
                configuredLease == null || snapshot.revision <= configuredSignalSent) return
            configuredSignalSent = snapshot.revision
            PlaybackWire.dsdEvidence(nextSequence(), body, PlaybackWireIds.CONFIGURED_SIGNAL_SNAPSHOT)
        }
        val result = try { RustPlaybackCallbacks.onEvent(runtime, token, data) } catch (error: Throwable) { rethrowFatal(error); PlaybackWireIds.BRIDGE_FAILED }
        if (result != PlaybackWireIds.ACK) close()
    }
    private fun emitPlatformDrmDetail(value: JSONObject) {
        val data = synchronized(this) {
            if (state != State.BUILT || wireMinor != 6 || !configuredMode) return
            PlaybackWire.dsdEvidence(nextSequence(), value.toString(), PlaybackWireIds.PLATFORM_DRM_VISIT_DETAIL)
        }
        val result = try { RustPlaybackCallbacks.onEvent(runtime, token, data) } catch (error: Throwable) { rethrowFatal(error); PlaybackWireIds.BRIDGE_FAILED }
        if (result != PlaybackWireIds.ACK) close()
    }
    private fun emitPlatformDrm(value: JSONObject) {
        val data = synchronized(this) {
            if (state != State.BUILT || wireMinor < 5 || !platformDrmMode) return
            PlaybackWire.dsdEvidence(nextSequence(), value.toString(), PlaybackWireIds.PLATFORM_DRM_REPORT)
        }
        val result = try { RustPlaybackCallbacks.onEvent(runtime, token, data) } catch (error: Throwable) { rethrowFatal(error); PlaybackWireIds.BRIDGE_FAILED }
        if (result != PlaybackWireIds.ACK) close()
    }
    private fun observeSelected(playback: UsbDacPlayback) {
        val controller = checkNotNull(playback.outputController)
        val scope = selectedScope ?: CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).also { selectedScope = it }
        scope.launch {
            var published = false
            combine(controller.selected, playback.signalPath) { selected, report -> selected to report }.collect { (selected, report) ->
                if (selected == null || dsdMode && report.dsdEvidence != null) {
                    if (dsdMode && published) { emit(PlaybackWireIds.SELECTED_CLEAR); published = false }
                    return@collect
                }
                if (!dsdMode || controller.outputCommitGeneration() != itemCommitBaseline) committedForItem = true
                val decision = selected.decision
                val source = decision.source ?: return@collect
                val wire = decision.wireFormat ?: return@collect
                fun tuple(rate: Int, count: Int, bits: Int, slot: Int, encoding: String, counter: Int?): JSONObject = JSONObject().put("rate", rate).put("channels", count).put("bits", bits).put("slot", slot).put("encoding", encoding).put("counter_rate", counter ?: 0)
                // Only the live sink's publication for this exact output lease may contribute
                // layout evidence. This does not assert a separate source occurrence identity.
                val bound = report.layoutOutputIdentity === selected
                fun channels(layout: dev.usbdac.media3.PcmLayoutDescriptor?): JSONArray =
                    JSONArray(layout?.orderedChannels?.map { it.position.name } ?: emptyList<String>())
                val wireChannels = if (wire.channelMap.all { it.position != CaptureChannelPosition.UNSPECIFIED })
                    JSONArray(wire.channelMap.map { it.position.name }) else JSONArray()
                val reportWire = report.wirePcmLayout?.orderedChannels
                val sourceChannels = report.sourcePcmLayout?.orderedChannels
                val order = report.wireToInput
                val mapped = bound && reportWire != null && sourceChannels != null && order != null &&
                    reportWire == wire.channelMap && sourceChannels.size == wire.channels && order.size == wire.channels &&
                    order.toSet() == (0 until wire.channels).toSet() && reportWire.indices.all { reportWire[it].position == sourceChannels[order[it]].position }
                val json = JSONObject().put("provenance", if (selected.session != null) "native_session" else "software_transport")
                    .put("requested", tuple(source.sampleRate, source.channels, source.bitDepth, 0, source.encoding.name, null))
                    .put("wire", tuple(wire.sampleRate, wire.channels, wire.validBits, wire.subslotBytes, wire.encoding.name, wire.counterRateHz))
                    .put("conversion", decision.processing?.description?.take(1024) ?: JSONObject.NULL)
                    .put("kind", decision.kind.name)
                    .put("reason", decision.reason.take(1024))
                    .put("guarantee", decision.guarantee.name)
                    .put("route", decision.route?.kind?.name ?: JSONObject.NULL)
                    .put("rejections", JSONArray(decision.alternativesRejected.take(8).map { it.why.take(256) }))
                    .put("source_channels", channels(if (mapped) report.sourcePcmLayout else null))
                    .put("producer_channels", channels(if (mapped) report.producerPcmLayout else null))
                    .put("wire_channels", wireChannels)
                    .put("wire_to_input", JSONArray(if (mapped) checkNotNull(order) else emptyList<Int>()))
                    .put("retirement", if (selected.hasUnresolvedRetirement) "unresolved" else "active")
                emitSelected(json.toString()); published = true
            }
        }
    }
    private fun observeDsd(playback: UsbDacPlayback) {
        val scope = selectedScope ?: CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).also { selectedScope = it }
        scope.launch {
            var last: List<Any?>? = null
            playback.signalPath.collect { report ->
                val dsd = report.dsdEvidence
                val marker = listOf(dsd?.key, dsd?.transport?.target, dsd?.original?.sourceEnded == true, dsd?.presentationEnded == true)
                if (marker == last) return@collect
                last = marker
                val value = if (dsd == null) JSONObject().put("active", false) else {
                    val key = dsd.key; val source = dsd.original; val transport = dsd.transport; val counter = dsd.outputCounter
                    JSONObject().put("active", true).put("occurrence", key.occurrence.occurrenceToken)
                        .put("queue_occurrence", key.occurrence.queueOccurrenceToken).put("observer", key.occurrence.observerToken)
                        .put("period_window_sequence", key.occurrence.periodId.windowSequenceNumber)
                        .put("descriptor_revision", key.occurrence.descriptorRevision).put("track", key.occurrence.trackId)
                        .put("seek_generation", key.occurrence.seekGeneration).put("source_identity", key.sourceIdentity)
                        .put("source_epoch", key.sourceEpoch).put("plan_revision", key.planRevision)
                        .put("bit_rate_hz", source.bitRateHz).put("channels", JSONArray(source.orderedChannels.map { it.name }))
                        .put("valid_bits", source.validBitsPerChannel).put("first_bit", source.firstSourceBit)
                        .put("consumed_bits", source.consumedValidBitsPerChannel).put("tail_bits", source.nonSourceTailBitsPerChannel)
                        .put("source_ended", source.sourceEnded).put("presentation_ended", dsd.presentationEnded)
                        .put("target", transport?.target ?: JSONObject.NULL).put("wire_rate_hz", transport?.wireRateHz ?: JSONObject.NULL)
                        .put("wire_slot_bytes", transport?.wireSubslotBytes ?: JSONObject.NULL)
                        .put("wire_order", JSONArray(transport?.wireOrder?.map { it.name } ?: emptyList<String>()))
                        .put("wire_to_source", JSONArray(transport?.wireToSource ?: emptyList<Int>()))
                        .put("accepted_producer_byte_frames", counter?.acceptedProducerByteFrames ?: JSONObject.NULL)
                        .put("played_byte_frames", counter?.playedByteFrames ?: JSONObject.NULL)
                        .put("counter_rate_hz", counter?.counterRateHz ?: JSONObject.NULL)
                        .put("counter_exactness", counter?.exactness ?: JSONObject.NULL)
                }
                val bytes = synchronized(this@RustPlaybackHandle) {
                    if (state != State.BUILT) return@collect
                    PlaybackWire.dsdEvidence(nextSequence(), value.toString())
                }
                val status = try { RustPlaybackCallbacks.onEvent(runtime, token, bytes) } catch (error: Throwable) { rethrowFatal(error); PlaybackWireIds.BRIDGE_FAILED }
                if (status != PlaybackWireIds.ACK) close()
            }
        }
    }
    private fun observeDsdConversion(playback: UsbDacPlayback) {
        val scope = selectedScope ?: CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).also { selectedScope = it }
        scope.launch {
            var key: dev.usbdac.media3.DsdOccurrenceKey? = null
            var ended = false; var sourceEnded = false; var lastNs = 0L
            playback.signalPath.collect { report ->
                val value = report.dsdConvertedPcm
                val current = value?.original?.key
                val now = System.nanoTime()
                if (current == key && (value?.conversionEnded == true) == ended && (value?.original?.sourceEnded == true) == sourceEnded &&
                    (current == null || now - lastNs < 2_000_000_000L)) return@collect
                key = current; ended = value?.conversionEnded == true; sourceEnded = value?.original?.sourceEnded == true; lastNs = now
                val json = if (value == null) JSONObject().put("active", false) else {
                    val source = value.original; val k = source.key; val span = value.span; val progress = value.progress
                    val base = JSONObject().put("active", true).put("occurrence", k.occurrence.occurrenceToken)
                        .put("queue_occurrence", k.occurrence.queueOccurrenceToken).put("observer", k.occurrence.observerToken)
                        .put("period_window_sequence", k.occurrence.periodId.windowSequenceNumber).put("descriptor_revision", k.occurrence.descriptorRevision)
                        .put("track", k.occurrence.trackId).put("seek_generation", k.occurrence.seekGeneration)
                        .put("source_identity", k.sourceIdentity).put("source_epoch", k.sourceEpoch).put("plan_revision", k.planRevision)
                        .put("bit_rate_hz", source.bitRateHz).put("channels", JSONArray(source.orderedChannels.map { it.name }))
                        .put("valid_bits", source.validBitsPerChannel).put("first_bit", source.firstSourceBit)
                        .put("consumed_bits", source.consumedValidBitsPerChannel).put("tail_bits", source.nonSourceTailBitsPerChannel)
                        .put("source_ended", source.sourceEnded).put("presentation_ended", false)
                        .put("target", JSONObject.NULL).put("wire_rate_hz", JSONObject.NULL).put("wire_slot_bytes", JSONObject.NULL)
                        .put("wire_order", JSONArray()).put("wire_to_source", JSONArray())
                        .put("accepted_producer_byte_frames", JSONObject.NULL).put("played_byte_frames", JSONObject.NULL)
                        .put("counter_rate_hz", JSONObject.NULL).put("counter_exactness", JSONObject.NULL)
                    JSONObject().put("active", true).put("source", base).put("source_epoch", span.key.identity.sourceEpoch)
                        .put("span_id", span.key.identity.spanId).put("settings", span.settingsIdentity)
                        .put("source_rate", span.sourceBitRateHz).put("pcm_rate", span.pcmRateHz)
                        .put("delay_byte_frames", span.algorithmicDelayByteFrames).put("replay_origin_bit", span.replayOriginBit)
                        .put("discarded_pcm_prefix", span.discardedPcmPrefix).put("pcm_start", span.pcmStartFrame).put("pcm_count", span.pcmFrameCount)
                        .put("source_start", span.sourceValidBitStart).put("source_end", span.sourceValidBitEndExclusive)
                        .put("start_remainder", span.startRemainder).put("end_remainder", span.endRemainder)
                        .put("phase", span.phase.name).put("exactness", span.exactness.name)
                        .put("accepted_pcm_frames", progress.acceptedProducerPcmFrames ?: JSONObject.NULL)
                        .put("discarded_pcm_frames", progress.discardedPcmFrames ?: JSONObject.NULL)
                        .put("span_retired", progress.retired).put("conversion_ended", value.conversionEnded)
                }
                val bytes = synchronized(this@RustPlaybackHandle) {
                    if (state != State.BUILT) return@collect
                    PlaybackWire.dsdEvidence(nextSequence(), json.toString(), PlaybackWireIds.DSD_CONVERSION)
                }
                val status = try { RustPlaybackCallbacks.onEvent(runtime, token, bytes) } catch (error: Throwable) { rethrowFatal(error); PlaybackWireIds.BRIDGE_FAILED }
                if (status != PlaybackWireIds.ACK) close()
            }
        }
    }
    private fun emitSelected(json: String) {
        val data = synchronized(this) {
            if (state != State.BUILT || !selectedMode) return
            PlaybackWire.selected(nextSequence(), json)
        }
        val result = try { RustPlaybackCallbacks.onEvent(runtime, token, data) } catch (error: Throwable) { rethrowFatal(error); PlaybackWireIds.BRIDGE_FAILED }
        if (result != PlaybackWireIds.ACK) close()
    }
    private fun emitControlResult(cmd: PlaybackCommand, outcome: dev.usbdac.player.PlayerControlResult) {
        if (outcome == dev.usbdac.player.PlayerControlResult.PENDING) return
        val result = when (outcome) {
            dev.usbdac.player.PlayerControlResult.APPLIED -> 0
            dev.usbdac.player.PlayerControlResult.UNSUPPORTED -> 1
            dev.usbdac.player.PlayerControlResult.UNAVAILABLE -> 2
            dev.usbdac.player.PlayerControlResult.REJECTED -> 3
            dev.usbdac.player.PlayerControlResult.STALE -> 4
            dev.usbdac.player.PlayerControlResult.PENDING -> return
        }
        val data = synchronized(this) {
            if (state != State.BUILT || wireMinor != 6 || !configuredMode) return
            PlaybackWire.controlResult(nextSequence(), cmd.id, cmd.value, cmd.kind - PlaybackWireIds.SET_PLAYER_GAIN + 1, result)
        }
        val status = try { RustPlaybackCallbacks.onEvent(runtime, token, data) } catch (error: Throwable) { rethrowFatal(error); PlaybackWireIds.BRIDGE_FAILED }
        if (status != PlaybackWireIds.ACK) close()
    }
    private fun emitState(p: Player) = emit(PlaybackWireIds.STATE, p.playbackState.toLong(), p.currentPosition, if (p.isPlaying) 1 else 0)
    private fun emit(kind: Int, vararg values: Long) {
        val data = synchronized(this) {
            if (state != State.BUILT) return
            PlaybackWire.event(kind, nextSequence(), *values)
        }
        val status = try { RustPlaybackCallbacks.onEvent(runtime, token, data) } catch (error: Throwable) { rethrowFatal(error); PlaybackWireIds.BRIDGE_FAILED }
        if (status != PlaybackWireIds.ACK) close()
    }
    private fun fail(code: Long) { emit(PlaybackWireIds.ERROR, code); close() }
    private fun retire() {
        val p = synchronized(this) { if (state != State.CLOSING) return; player }
        if (p == null) {
            val empty = synchronized(this) { !builderAttempted && wireMinor >= 4 }
            if (empty) {
                val proof = checkNotNull(prebuild)
                synchronized(this) {
                    prebuildSealed = true; proof.closeAdmission()
                    if (pending == 0) proof.commandFinished()
                    if (bootstrapStopped) proof.threadStopped()
                }
                retirement.bind(proof.snapshots); observeRetirement(proof.snapshots)
                val orphan = synchronized(this) { preparedPlaybackThread.also { preparedPlaybackThread = null } }
                orphan?.quitSafely()
                if (orphan != null) try { playbackBootstrap.execute {
                    try { orphan.join(); synchronized(this) { bootstrapStopped = true }; proof.threadStopped() }
                    catch (_: InterruptedException) { Thread.currentThread().interrupt(); proof.threadUnknown("bootstrap join interrupted") }
                } } catch (_: java.util.concurrent.RejectedExecutionException) { proof.threadUnknown("bootstrap join queue full") }
            }
        }
        if (wireMinor == PlaybackWireIds.CONFIGURED_MINOR && configuredMode) p?.drainConfiguredSignalEvents()?.forEach(::emitConfiguredSignal)
        selectedScope?.cancel(); selectedScope = null
        synchronized(this) { pendingControls.clear() }
        p?.outputControls?.setAsyncCompletionListener(null)
        try { p?.release(); retirement.releaseReturned() } catch (error: Throwable) { rethrowFatal(error); retirement.releaseFailed() }
        if (wireMinor == PlaybackWireIds.CONFIGURED_MINOR && configuredMode) {
            p?.drainConfiguredSignalEvents()?.forEach(::emitConfiguredSignal)
            p?.configuredSignal?.value?.let(::emitConfiguredSignal)
        }
        val outcome = retirement.terminalOutcome()
        if (wireMinor < 4 || outcome != PlaybackWireIds.UNRESOLVED) publishTerminal(outcome)
        else if (!RuntimeRetirementReceipt.schedule(750) { publishTerminal(retirement.terminalOutcome()) }) publishTerminal(PlaybackWireIds.UNRESOLVED)
    }
    private fun observeRetirement(source: kotlinx.coroutines.flow.StateFlow<dev.usbdac.player.PlaybackRetirementSnapshot>) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        retirementScope = scope
        scope.launch {
            source.collect { snapshot ->
                val closed = synchronized(this@RustPlaybackHandle) { state == State.CLOSING || state == State.RETIRED }
                if (!closed || !retirement.releaseCompleted()) return@collect
                if (wireMinor == PlaybackWireIds.CONFIGURED_MINOR && configuredMode) synchronized(this@RustPlaybackHandle) { player }?.noteConfiguredRetirement(snapshot)
                if (snapshot.admissionSealed && snapshot.cleanupReady && !retirement.configuredDone()) scheduleConfiguredCleanup(snapshot)
                val outcome = retirement.terminalOutcome()
                if (outcome != PlaybackWireIds.UNRESOLVED) publishTerminal(outcome)
                maybePublishCleanup(snapshot)
            }
        }
    }
    private fun scheduleConfiguredCleanup(snapshot: dev.usbdac.player.PlaybackRetirementSnapshot) {
        synchronized(this) {
            if (configuredCleanupScheduled || retirement.configuredDone() || configuredLeaseClaimRejected || configuredCleanupAttempts >= 8) return
            configuredCleanupScheduled = true; configuredCleanupAttempts++
        }
        if (!RuntimeRetirementReceipt.schedule(0) {
            val done = retireConfiguredBinding()
            synchronized(this) { configuredCleanupScheduled = false }
            if (done) {
                retirement.configuredRetired()
                val outcome = retirement.terminalOutcome()
                if (outcome != PlaybackWireIds.UNRESOLVED) publishTerminal(outcome)
                maybePublishCleanup(snapshot)
            } else {
                val retry = synchronized(this) { !configuredLeaseClaimRejected && configuredCleanupAttempts < 8 }
                if (retry) RuntimeRetirementReceipt.schedule(2000) { scheduleConfiguredCleanup(snapshot) }
            }
        }) synchronized(this) { configuredCleanupScheduled = false }
    }
    private fun maybePublishCleanup(snapshot: dev.usbdac.player.PlaybackRetirementSnapshot) {
        if (!retirement.configuredDone()) return
        val manifest = snapshot.manifest ?: return
        if (!snapshot.admissionSealed || !snapshot.cleanupReady || snapshot.participants.size > 64 || snapshot.completed.size > 64) return
        val seq: Long; val proof: ByteArray
        synchronized(this) {
            if (disposed || terminal == null || cleanup != null || closeSequence <= 0) return
            seq = nextSequence(); cleanupSequence = seq
            fun identity(item: dev.usbdac.player.PlaybackParticipantIdentity) = JSONObject().put("id", item.instanceId).put("generation", item.generation).put("kind", item.kind)
            fun summary(item: dev.usbdac.player.PlaybackRetirementSummary) = JSONObject().put("kind", item.kind)
                .put("quiescent", item.quiescentCount).put("not_applicable", item.notApplicableCount)
                .put("failed", item.failedCount).put("digest", item.orderedDigest)
            val expected = JSONArray(manifest.identities.map(::identity)); val completed = JSONArray(manifest.completed.map(::summary))
            val canonical = buildString {
                append("USBDAC_MANIFEST_V1\n"); append(snapshot.generation); append('\n')
                manifest.identities.sortedBy { it.instanceId }.forEach { append("I:"); append(it.instanceId); append(':'); append(it.generation); append(':'); append(it.kind); append('\n') }
                manifest.completed.sortedBy { it.kind }.forEach { append("S:"); append(it.kind); append(':'); append(it.quiescentCount); append(':'); append(it.notApplicableCount); append(':'); append(it.failedCount); append(':'); append(it.orderedDigest); append('\n') }
            }
            val manifestId = java.security.MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it.toInt() and 255) }
            val records = JSONArray(snapshot.participants.map { item -> JSONObject().put("id", item.instanceId).put("generation", item.generation)
                .put("kind", item.kind).put("state", item.state.name).put("failure", item.failureObserved).put("loop_pending", item.loopPending).put("reason", item.reason ?: JSONObject.NULL) })
            val body = JSONObject().put("magic", "USBDAC_CLEANUP").put("version", 1).put("runtime", runtime).put("playback", token)
                .put("close_sequence", closeSequence).put("cleanup_sequence", seq).put("lifecycle_generation", snapshot.generation)
                .put("manifest", "usbdac-core-retirement-v1").put("manifest_id", manifestId).put("expected", expected).put("completed", completed).put("records", records)
            proof = body.toString().toByteArray(Charsets.UTF_8)
            if (proof.size > 65536) { cleanupSequence = 0; return }
            cleanup = proof
        }
        sendCleanup(seq, proof)
    }
    private fun sendCleanup(sequence: Long, proof: ByteArray) {
        val status = try { RustPlaybackCallbacks.onCleanup(runtime, token, sequence, proof.clone()) }
            catch (error: Throwable) { rethrowFatal(error); PlaybackWireIds.BRIDGE_FAILED }
        if (status == PlaybackWireIds.ACK || status == PlaybackWireIds.DUPLICATE) return
        val retry = synchronized(this) { if (cleanupRetryCount >= 8 || cleanupSequence != sequence) false else { cleanupRetryCount++; true } }
        if (retry) RuntimeRetirementReceipt.schedule(minOf(5000L, 100L shl minOf(cleanupRetryCount, 5))) { sendCleanup(sequence, proof) }
    }
    private fun publishTerminal(outcome: Int) {
        val seq: Long
        val receipt: ByteArray
        synchronized(this) {
            if (disposed || terminal != null) return
            seq = nextSequence(); closeSequence = seq; receipt = PlaybackWire.receipt(seq, outcome); terminal = receipt; state = State.RETIRED
            // The stock source/AudioTrack seams do not yet prove quiescence. Keep the player lease.
        }
        try { RustPlaybackCallbacks.onRetired(runtime, token, seq, outcome, receipt.clone()) } catch (error: Throwable) { rethrowFatal(error); /* readback retains receipt */ }
        if (wireMinor >= 4) {
            val state = synchronized(this) { player?.retirementSnapshot?.value ?: if (prebuildSealed) prebuild?.snapshots?.value else null }
            state?.let(::maybePublishCleanup)
        }
    }
}
