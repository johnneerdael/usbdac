package dev.usbdac.validator

import android.content.Context
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Handler
import android.os.Looper
import android.os.Build
import dev.usbdac.DacDeviceInfo
import dev.usbdac.player.OutputFactoryAudit
import dev.usbdac.player.UsbDacPlayer
import dev.usbdac.media3.OutputSource
import dev.usbdac.media3.OpenedOutput
import dev.usbdac.StreamRequest
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Sequential phase coordinator. Called on Capture's worker; all Player commands run on main. */
internal class FileFormatRun(private val app: Context, private val directory: File, private val selected: DacDeviceInfo?,
    private val onPhase: (String) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var cancelled = false
    @Volatile private var current: FileFormatPlayback? = null
    @Volatile private var currentNegative: FileFormatNegativePlayback? = null
    @Volatile private var currentWavPackPolicy: WavPackPolicyPlayback? = null
    @Volatile private var currentMixed: WavPackMixedPlayback? = null
    @Volatile private var currentBoundary: WavPackBoundaryPlayback? = null
    @Volatile private var selectedDetached = false
    @Volatile private var currentPass: String? = null
    fun cancel() { cancelled = true; current?.cancel(); currentNegative?.cancel(); currentWavPackPolicy?.cancel(); currentMixed?.cancel(); currentBoundary?.cancel() }

    fun execute(): FileFormatStore {
        val receiver = if (selected == null) null else object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != UsbManager.ACTION_USB_DEVICE_DETACHED) return
                val device: UsbDevice? = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                    else @Suppress("DEPRECATION") intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                if (device?.deviceName == selected.deviceName && device.deviceId == selected.device.deviceId) {
                    selectedDetached = true
                    if (currentPass == "hardware") current?.cancel()
                }
            }
        }
        if (receiver != null) {
            val filter = IntentFilter(UsbManager.ACTION_USB_DEVICE_DETACHED)
            if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            else @Suppress("DEPRECATION") app.registerReceiver(receiver, filter)
        }
        return try { executePhases() } finally { if (receiver != null) app.unregisterReceiver(receiver) }
    }
    private fun runFactoryGuardNegative(): JSONObject {
        val result = AtomicReference<JSONObject?>(); val done = CountDownLatch(1)
        main.post {
            val unused = object : OutputSource {
                override fun open(request: StreamRequest): OpenedOutput = error("guarded target must not open")
                override fun close(output: OpenedOutput) = Unit
                override fun takeLookAgain() = false
                override fun setVolumeMultiplier(multiplier: Float) = Unit
            }
            val audit = OutputFactoryAudit.silentSuppliedPcm("blocked-negative", unused, null, "blocked-negative")
            var unexpectedPlayer = false
            try { val handle = UsbDacPlayer.Builder(app).setAndroidPcmOutput().setOutputFactoryAudit(audit).build(); unexpectedPlayer = true; handle.release() }
            catch (_: IllegalStateException) { }
            val evidence = audit.snapshot()
            val passed = !unexpectedPlayer && evidence.forbiddenAttempts == 1 && evidence.suppliedPcmFactories == 0 &&
                evidence.events == listOf("blocked:ANDROID_AUDIO_OUTPUT") && !evidence.compositionVerified
            result.set(JSONObject().put("status", if (passed) "expected_rejection" else "failed")
                .put("blocked_attempts", evidence.forbiddenAttempts).put("unexpected_player_created", unexpectedPlayer)
                .put("physical_creation_evidence", evidence.physicalCreationEvidence).put("events", JSONArray(evidence.events)))
            done.countDown()
        }
        if (!done.await(5, TimeUnit.SECONDS)) throw IllegalStateException("Factory negative timed out")
        return checkNotNull(result.get())
    }
    private fun runProtectedNegative(corpus: ReferenceCorpus.Corpus): FileFormatNegativePlayback.Result {
        val result = AtomicReference<FileFormatNegativePlayback.Result?>(); val done = CountDownLatch(1)
        val gate = Any(); var expired = false
        main.post {
            val probe = FileFormatNegativePlayback(app, corpus.protectedInput, corpus.cases.single { it.id == "alac24-mov" }) {
                result.set(it); currentNegative = null; done.countDown()
            }
            synchronized(gate) { if (expired) { done.countDown(); return@post }; currentNegative = probe; if (cancelled) probe.cancel() else probe.start() }
        }
        if (!done.await(30, TimeUnit.SECONDS)) {
            synchronized(gate) { expired = true; currentNegative?.cancel() }
            if (!done.await(5, TimeUnit.SECONDS)) throw IllegalStateException("Protected negative retirement unresolved")
        }
        return result.get() ?: throw IllegalStateException("Protected negative start timed out")
    }
    private fun runWrongReferenceNegative(reference: ReferenceCorpus.Case, wrongBytes: ByteArray): Pair<FileFormatPlayback.Result, String> {
        val wrongHash = ReferenceCorpus.sha256(wrongBytes)
        val wrongCase = reference.copy(expectedPcm = wrongBytes, referenceSha256 = wrongHash)
        val comparison = ValidatingOutputSource(wrongCase); val result = AtomicReference<FileFormatPlayback.Result?>(); val done = CountDownLatch(1)
        val gate = Any(); var expired = false
        main.post {
            val player = FileFormatPlayback(app, wrongCase, comparison, comparison, true) { result.set(it); current = null; done.countDown() }
            synchronized(gate) { if (expired) { done.countDown(); return@post }; current = player; if (cancelled) player.cancel() else player.start() }
        }
        if (!done.await(40, TimeUnit.SECONDS)) {
            synchronized(gate) { expired = true; current?.cancel() }
            if (!done.await(5, TimeUnit.SECONDS)) throw IllegalStateException("Wrong-reference retirement unresolved")
        }
        return (result.get() ?: throw IllegalStateException("Wrong-reference start timed out")) to wrongHash
    }
    private fun executePhases(): FileFormatStore {
        val corpus = ReferenceCorpus.load(app, File(app.cacheDir, "file-format-${directory.name}"))
        val phases = JSONArray().put(JSONObject().put("planned_phase_id", "wav32-3ch-unsupported/software/1")
            .put("case_id", "wav32-3ch-unsupported").put("pass", "software"))
        for (id in listOf("factory-guard-negative", "protected-native-negative", "wrong-reference-negative"))
            phases.put(JSONObject().put("planned_phase_id", "$id/software/1").put("case_id", id).put("pass", "software"))
        for (name in corpus.openMptNegatives.keys.sorted()) phases.put(JSONObject().put("planned_phase_id", "openmpt-negative-$name/software/1")
            .put("case_id", "openmpt-negative-$name").put("pass", "software"))
        for (case in corpus.cases) {
            for (pass in listOf("software", "hardware")) phases.put(JSONObject().put("planned_phase_id", "${case.id}/$pass/1")
                .put("case_id", case.id).put("pass", pass))
        }
        phases.put(JSONObject().put("planned_phase_id", "wavpack-boundary-seeks/software/1").put("case_id", "wavpack-boundary-seeks").put("pass", "software"))
        for (kind in WavPackPolicyPlayback.Kind.entries) phases.put(JSONObject().put("planned_phase_id", "wavpack-${kind.name.lowercase().replace('_', '-')}/software/1")
            .put("case_id", "wavpack-${kind.name.lowercase().replace('_', '-')}").put("pass", "software"))
        for (id in listOf("wavpack-wrong-reference", "wavpack-mixed-player", "openmpt-mixed-player")) phases.put(JSONObject().put("planned_phase_id", "$id/software/1").put("case_id", id).put("pass", "software"))
        val wrongBase = corpus.cases.first { it.native }
        val wrongBytes = checkNotNull(wrongBase.expectedPcm).copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
        val wrongHash = ReferenceCorpus.sha256(wrongBytes)
        val caseDetails = JSONArray(corpus.cases.map { case -> JSONObject().put("case_id", case.id).put("codec", case.codec)
            .put("container", case.container).put("sample_rate", case.sampleRate).put("channels", case.channels)
            .put("source_valid_bits", if (case.renderedTracker) JSONObject.NULL else case.sourceValidBits).put("producer_storage_bits", 32)
            .put("expected_render_frames", if (case.renderedTracker) case.frames else JSONObject.NULL)
            .put("valid_frames", if (case.renderedTracker) JSONObject.NULL else case.frames)
            .put("seek_ms", case.seekMs).put("seek_start_frame", case.expectedSeekFrame()).put("nominal_tail_frames", case.nominalTailFrames)
            .put("media_sha256", case.mediaSha256).put("reference_sha256", if (case.referenceSha256.isEmpty()) JSONObject.NULL else case.referenceSha256)
            .put("reference_kind", case.referenceKind)
            .put("render_plan_repeat_count", if (case.renderedTracker) case.trackerRepeatCount else JSONObject.NULL)
            .put("render_settings_identity", if (case.renderedTracker) case.trackerSettingsIdentity ?: OpenMptCorpus.SETTINGS else JSONObject.NULL)
            .put("channel_order_evidence", case.channelOrderEvidence).put("numeric_kind", case.numericKind.name).put("fidelity", case.fidelity ?: JSONObject.NULL)
            .put("correction_sha256", case.wavPackAssociation?.correctionSha256 ?: JSONObject.NULL).put("operations", JSONArray(case.operations.sorted())) })
        val plan = JSONObject().put("schema_version", 1).put("suite", "file_formats").put("scope", "development_wav32_native_wavpack_and_plain_tracker_local_subset")
            .put("run_id", directory.name).put("mode", if (selected == null) "software_only" else "software_plus_selected_dac")
            .put("corpus_sha256", corpus.manifestSha256).put("native_manifest_sha256", corpus.nativeManifestSha256)
            .put("native_provenance_sha256", corpus.nativeProvenanceSha256).put("wavpack_manifest_sha256", corpus.wavPackManifestSha256)
            .put("openmpt_manifest_sha256", ReferenceCorpus.sha256(corpus.openMptManifest)).put("openmpt_ordinary_ledger_sha256", ReferenceCorpus.sha256(corpus.openMptLedger))
            .put("openmpt_source_ledger_sha256", ReferenceCorpus.sha256(corpus.openMptSourceLedger))
            .put("cases", caseDetails)
            .put("wrong_reference", JSONObject().put("base_case_id", wrongBase.id).put("transformation", "xor byte 0 with 1")
                .put("sha256", wrongHash).put("file", "wrong-reference.pcm"))
            .put("protected_negative", JSONObject().put("base_case_id", "alac24-mov").put("transformation", "stsd sample-entry FourCC alac to enca")
                .put("offset", corpus.protectedEntryOffset).put("sha256", corpus.protectedInputSha256))
            .put("build_version", BuildConfig.VERSION_NAME)
            .put("sdk", Build.VERSION.SDK_INT).put("abi", Build.SUPPORTED_ABIS.firstOrNull()).put("phases", phases)
            .put("selected_device", selected?.let { JSONObject().put("device_name", it.deviceName).put("device_id", it.device.deviceId)
                .put("vendor_id", it.vendorId).put("product_id", it.productId) } ?: JSONObject.NULL)
        val store = FileFormatStore.create(directory, plan, corpus.manifest, corpus.nativeManifest, corpus.nativeProvenance, wrongBytes, corpus.protectedInput.readBytes(), corpus.wavPackManifest, corpus.openMptManifest, corpus.openMptLedger, corpus.openMptSourceLedger)
        val negativeId = "wav32-3ch-unsupported/software/1"
        store.writer().append("phase_started", "$negativeId:start", JSONObject().put("planned_phase_id", negativeId))
        onPhase("Checking unsupported three-channel WAV")
        val negativeRef = AtomicReference<FileFormatNegativePlayback.Result?>()
        val negativeDone = CountDownLatch(1)
        val negativeGate = Any()
        var negativeExpired = false
        main.post {
            val probe = FileFormatNegativePlayback(app, corpus.unsupportedFile) {
                negativeRef.set(it); currentNegative = null; negativeDone.countDown()
            }
            synchronized(negativeGate) {
                if (negativeExpired) { negativeDone.countDown(); return@post }
                currentNegative = probe
                if (cancelled) probe.cancel() else probe.start()
            }
        }
        if (!negativeDone.await(30, TimeUnit.SECONDS)) {
            synchronized(negativeGate) { negativeExpired = true; currentNegative?.cancel() }
            if (!negativeDone.await(5, TimeUnit.SECONDS)) throw IllegalStateException("Negative player retirement unresolved")
        }
        val negative = negativeRef.get() ?: throw IllegalStateException("Negative player start timed out")
        if (!negative.released) {
            store.writer().append("phase_diagnostic", "$negativeId:retirement-unresolved", JSONObject().put("planned_phase_id", negativeId)
                .put("primary_reason", negative.outcome).put("retirement_detail", "unsupported negative player release unresolved"))
            throw IllegalStateException("Unsupported negative retirement unresolved; phase remains uncommitted")
        }
        val negativeStatus = if (cancelled) "cancelled" else if (negative.expectedRejection) "expected_rejection" else "failed"
        store.writer().append("phase_terminal", "$negativeId:terminal", JSONObject().put("planned_phase_id", negativeId)
            .put("status", negativeStatus).put("error_code", negative.errorCode).put("target_open_attempts", negative.attemptedTargetOpens)
            .put("retired", negative.released).put("outcome", negative.outcome)
            .put("observed_audio_tracks", JSONArray(negative.tracks.map { track -> JSONObject().put("channels", track.channels)
                .put("support", track.support).put("selected", track.selected).put("mime", track.mime) }))
            .put("guard_kind", "closed_supplied_output").put("physical_factory_status", "structurally_absent"))
        store.materialize(); onPhase("Unsupported input: $negativeStatus")
        val auditId = "factory-guard-negative/software/1"
        store.writer().append("phase_started", "$auditId:start", JSONObject().put("planned_phase_id", auditId))
        val auditNegative = if (cancelled) JSONObject().put("status", "not_run").put("reason", "cancelled_before_start") else runFactoryGuardNegative()
        store.writer().append("phase_terminal", "$auditId:terminal", auditNegative.put("planned_phase_id", auditId))
        store.materialize()
        if (!cancelled && auditNegative.optString("status") != "expected_rejection")
            throw IllegalStateException("Physical factory guard negative did not prove fail-before-create")
        val protectedId = "protected-native-negative/software/1"
        store.writer().append("phase_started", "$protectedId:start", JSONObject().put("planned_phase_id", protectedId))
        val protectedNegative = if (cancelled) null else runProtectedNegative(corpus)
        if (protectedNegative != null && !protectedNegative.released) {
            store.writer().append("phase_diagnostic", "$protectedId:retirement-unresolved", JSONObject().put("planned_phase_id", protectedId)
                .put("primary_reason", protectedNegative.outcome).put("native_evidence", protectedNegative.nativeEvidence ?: JSONObject.NULL))
            throw IllegalStateException("Protected negative retirement unresolved; phase remains uncommitted")
        }
        store.writer().append("phase_terminal", "$protectedId:terminal", JSONObject().put("planned_phase_id", protectedId)
            .put("status", if (protectedNegative == null) "not_run" else if (protectedNegative.expectedRejection) "expected_rejection" else "failed")
            .put("reason", protectedNegative?.outcome ?: "cancelled_before_start").put("target_open_attempts", protectedNegative?.attemptedTargetOpens)
            .put("native_evidence", protectedNegative?.nativeEvidence ?: JSONObject.NULL).put("source_sha256", corpus.protectedInputSha256))
        store.materialize()
        val wrongId = "wrong-reference-negative/software/1"
        store.writer().append("phase_started", "$wrongId:start", JSONObject().put("planned_phase_id", wrongId))
        val wrong = if (cancelled) null else runWrongReferenceNegative(wrongBase, wrongBytes)
        if (wrong != null && !wrong.first.retirementObserved) {
            store.writer().append("phase_diagnostic", "$wrongId:retirement-unresolved", JSONObject().put("planned_phase_id", wrongId)
                .put("primary_reason", wrong.first.reason).put("retirement_detail", wrong.first.retirementDetail)
                .put("native_evidence", wrong.first.nativeEvidence ?: JSONObject.NULL))
            throw IllegalStateException("Wrong-reference negative retirement unresolved; phase remains uncommitted")
        }
        val wrongExpected = wrong != null && wrong.first.reason == "native_full_reference_mismatch" &&
            wrong.first.releaseFailure == null && wrong.first.retirementObserved && !wrong.first.fullReferenceMatches
        store.writer().append("phase_terminal", "$wrongId:terminal", JSONObject().put("planned_phase_id", wrongId)
            .put("status", if (wrong == null) "not_run" else if (wrongExpected) "expected_rejection" else "failed")
            .put("reason", wrong?.first?.reason ?: "cancelled_before_start").put("wrong_reference_sha256", wrong?.second)
            .put("native_evidence", wrong?.first?.nativeEvidence ?: JSONObject.NULL))
        store.materialize()
        for ((name, file) in corpus.openMptNegatives.toSortedMap()) {
            val id = "openmpt-negative-$name/software/1"; store.writer().append("phase_started", "$id:start", JSONObject().put("planned_phase_id", id))
            if (cancelled) {
                store.writer().append("phase_terminal", "$id:terminal", JSONObject().put("planned_phase_id", id).put("status", "not_run").put("reason", "cancelled_before_start"))
                store.materialize(); continue
            }
            val result = AtomicReference<FileFormatNegativePlayback.Result?>(); val done = CountDownLatch(1); val gate = Any(); var expired = false
            main.post {
                synchronized(gate) {
                    if (expired) { done.countDown(); return@post }
                    val probe = FileFormatNegativePlayback(app, file, trackerCase = corpus.cases.first { it.renderedTracker }) {
                        result.set(it); currentNegative = null; done.countDown()
                    }
                    currentNegative = probe; if (cancelled) probe.cancel() else probe.start()
                }
            }
            if (!done.await(30, TimeUnit.SECONDS)) { synchronized(gate) { expired = true; currentNegative?.cancel() }; if (!done.await(5, TimeUnit.SECONDS)) throw IllegalStateException("Tracker negative retirement unresolved") }
            val receipt = result.get() ?: throw IllegalStateException("Tracker negative start timed out")
            if (!receipt.released) throw IllegalStateException("Tracker negative retirement unresolved")
            store.writer().append("phase_terminal", "$id:terminal", JSONObject().put("planned_phase_id", id)
                .put("status", if (receipt.expectedRejection) "expected_rejection" else "failed").put("reason", receipt.outcome)
                .put("target_open_attempts", receipt.attemptedTargetOpens).put("native_evidence", receipt.nativeEvidence ?: JSONObject.NULL))
            store.materialize()
        }
        var hardwareIneligible: String? = null
        var correctedControlPassed = false
        var pureWavPackPassed = false
        val trackerControlsPassed = mutableSetOf<String>()
        for (case in corpus.cases) {
            var softwarePassed = false
            for (pass in listOf("software", "hardware")) {
                val id = "${case.id}/$pass/1"
                val payload = JSONObject().put("planned_phase_id", id)
                store.writer().append("phase_started", "$id:start", payload)
                if (pass == "hardware" && selected != null) {
                    val manager = app.getSystemService(Context.USB_SERVICE) as UsbManager
                    val attached = manager.deviceList[selected.deviceName]
                    if (selectedDetached || attached == null || attached.deviceId != selected.device.deviceId ||
                        attached.vendorId != selected.vendorId || attached.productId != selected.productId) hardwareIneligible = "prior_detach"
                }
                val skip = when {
                    cancelled -> "cancelled_before_start"
                    pass == "hardware" && selected == null -> "no_dac"
                    pass == "hardware" && hardwareIneligible != null -> hardwareIneligible
                    pass == "hardware" && !softwarePassed -> "software_not_qualified"
                    else -> null
                }
                val terminal = if (skip != null) payload.put("status", "not_run").put("reason", skip) else {
                    onPhase("Running ${case.id} $pass")
                    val comparator = ValidatingOutputSource(case)
                    val hardware = if (pass == "hardware") FileFormatHardware(app, requireNotNull(selected), comparator) else null
                    currentPass = pass
                    val resultRef = AtomicReference<FileFormatPlayback.Result?>()
                    val done = CountDownLatch(1)
                    val gate = Any()
                    var startExpired = false
                    main.post {
                        val player = FileFormatPlayback(app, case, hardware ?: comparator, comparator, pass == "software") {
                            resultRef.set(it); current = null; done.countDown()
                        }
                        synchronized(gate) {
                            if (startExpired) { done.countDown(); return@post }
                            current = player
                            if (cancelled) player.cancel() else player.start()
                        }
                    }
                    val waitSeconds = if (case.trackerRepeatCount > 0) 160 else if (case.renderedTracker) 85 else 40
                    var remaining = waitSeconds
                    var finished = false
                    while (remaining > 0 && !finished) { val slice = minOf(remaining, 30); finished = done.await(slice.toLong(), TimeUnit.SECONDS); remaining -= slice }
                    if (!finished) {
                        synchronized(gate) { startExpired = true; current?.cancel() }
                        if (!done.await(5, TimeUnit.SECONDS))
                            throw IllegalStateException("Player retirement unresolved; phase remains uncommitted")
                    }
                    currentPass = null
                    val result = resultRef.get() ?: throw IllegalStateException("Player start timed out; phase remains uncommitted")
                    if (hardware?.retirementFailed == true || !result.retirementObserved) {
                        store.writer().append("phase_diagnostic", "$id:retirement-unresolved", JSONObject()
                            .put("planned_phase_id", id).put("primary_reason", result.reason).put("release_failure", result.releaseFailure)
                            .put("retirement_detail", result.retirementDetail ?: "output retirement unresolved")
                            .put("native_evidence", result.nativeEvidence ?: JSONObject.NULL))
                        store.materialize()
                        throw IllegalStateException("Player retirement unresolved; phase remains uncommitted (primary: ${result.reason})")
                    }
                    if (pass == "hardware" && (selectedDetached || result.dacErrorCode == "DEVICE_LOST")) hardwareIneligible = "prior_detach"
                    if (pass == "hardware" && result.dacErrorCode == "PERMISSION_DENIED") hardwareIneligible = "permission_missing"
                    val coreChecks = result.reason == "ended" && result.releaseFailure == null && result.fullReferenceMatches && result.seekMatches &&
                        result.positionsValid && result.retirementObserved && result.drained == true && !result.attenuationRequested &&
                        (!result.pauseApplicable || result.pauseValid) && result.playlistValid && result.metadataValid && negative.expectedRejection &&
                        (!case.native || result.nativeKeyedValid)
                    val transport = hardware?.diagnostics().orEmpty()
                    val transportValid = hardware != null && transport.isNotEmpty() && transport.all { sample ->
                        sample.optString("route") == "DIRECT_USB" && sample.optBoolean("retired") &&
                            sample.optLong("lost_frames", -1) == 0L && sample.optLong("urb_timeouts", -1) == 0L &&
                            sample.optLong("feedback_errors", -1) == 0L && sample.optLong("underruns", -1) == 0L
                    } && transport.last().optBoolean("drained") && transport.last().optLong("completed_transfers", 0) > 0 &&
                        transport.last().optLong("frames_completed", 0) > 0
                    val status = when {
                        pass == "hardware" && selectedDetached -> "device_lost"
                        result.reason == "cancelled" -> "cancelled"
                        result.dacErrorCode == "DEVICE_LOST" -> "device_lost"
                        result.dacErrorCode == "UNSUPPORTED" -> "unsupported_route"
                        pass == "hardware" && result.dacErrorCode == "PERMISSION_DENIED" -> "not_run"
                        result.dacErrorCode == "VOLUME_UNAVAILABLE" && result.dacErrorDetail?.startsWith("safe_level_unavailable") == true -> "not_run"
                        !coreChecks -> "failed"
                        pass == "software" -> "passed_software"
                        transportValid -> "passed_usb"
                        else -> "inconclusive"
                    }
                    softwarePassed = pass == "software" && status == "passed_software"
                    if (case.renderedTracker && softwarePassed) trackerControlsPassed += case.id
                    if (case.id == "wv-i16-corrected" && softwarePassed) correctedControlPassed = true
                    if (case.id == "wv-i16-pure" && softwarePassed) pureWavPackPassed = true
                    payload.put("status", status).put("reason", when {
                        result.dacErrorCode == "VOLUME_UNAVAILABLE" && result.dacErrorDetail?.startsWith("safe_level_unavailable") == true -> "safe_level_refused"
                        pass == "hardware" && result.dacErrorCode == "PERMISSION_DENIED" -> "permission_missing"
                        coreChecks && pass == "hardware" && !transportValid -> "transport_checks_incomplete"
                        else -> result.reason
                    })
                        .put("full_reference_matches", result.fullReferenceMatches).put("seek_matches", result.seekMatches)
                        .put("positions_valid", result.positionsValid).put("pause_valid", result.pauseValid)
                        .put("pause_status", if (!result.pauseApplicable) "not_applicable_short" else if (result.pauseValid) "passed" else "failed")
                        .put("playlist_valid", result.playlistValid).put("native_keyed_valid", result.nativeKeyedValid)
                        .put("native_evidence", result.nativeEvidence ?: JSONObject.NULL).put("channel_order_evidence", case.channelOrderEvidence)
                        .put("assigned_media_item_identity_valid", result.metadataValid).put("container_metadata_status", "unavailable_no_required_tags").put("negative_rejection_valid", negative.expectedRejection)
                        .put("retirement_observed", result.retirementObserved).put("release_failure", result.releaseFailure)
                        .put("drained", result.drained).put("attenuation_requested", result.attenuationRequested)
                        .put("dac_error_code", result.dacErrorCode).put("dac_error_detail", result.dacErrorDetail)
                        .put("transport_valid", transportValid).put("transport", JSONArray(transport))
                        .put("producer_reference_boundary", "accepted_output_source_bytes")
                        .put("target_wire_digest", JSONObject.NULL)
                }
                store.writer().append("phase_terminal", "$id:terminal", terminal)
                store.materialize()
                onPhase("${case.id} $pass: ${terminal.getString("status")}")
            }
        }
        val boundaryId = "wavpack-boundary-seeks/software/1"
        store.writer().append("phase_started", "$boundaryId:start", JSONObject().put("planned_phase_id", boundaryId))
        val boundary = if (cancelled || !correctedControlPassed) JSONObject().put("status", "not_run")
            .put("reason", if (cancelled) "cancelled_before_start" else "corrected_control_not_qualified") else {
            val result = AtomicReference<JSONObject?>(); val done = CountDownLatch(1); val gate = Any(); var expired = false
            main.post {
                val probe = WavPackBoundaryPlayback(app, corpus.cases.single { it.id == "wv-i16-corrected" }) { result.set(it); currentBoundary = null; done.countDown() }
                synchronized(gate) { if (expired) { done.countDown(); return@post }; currentBoundary = probe; if (cancelled) probe.cancel() else probe.start() }
            }
            if (!done.await(50, TimeUnit.SECONDS)) {
                synchronized(gate) { expired = true; currentBoundary?.cancel() }
                if (!done.await(5, TimeUnit.SECONDS)) {
                    store.writer().append("phase_diagnostic", "$boundaryId:retirement-unresolved", JSONObject().put("planned_phase_id", boundaryId)
                        .put("primary_reason", "boundary_timeout").put("lease_state", "unresolved")); store.materialize()
                    throw IllegalStateException("WavPack boundary retirement unresolved")
                }
            }
            result.get() ?: throw IllegalStateException("WavPack boundary start timed out")
        }
        if (boundary.optString("status") == "unresolved") {
            store.writer().append("phase_diagnostic", "$boundaryId:retirement-unresolved", JSONObject().put("planned_phase_id", boundaryId)
                .put("primary_reason", boundary.optString("reason")).put("lease_evidence", boundary)); store.materialize()
            throw IllegalStateException("WavPack boundary retirement unresolved")
        }
        store.writer().append("phase_terminal", "$boundaryId:terminal", boundary.put("planned_phase_id", boundaryId)); store.materialize()
        // The normal un-injected corrected case above must pass before any fault attempt.
        for (kind in WavPackPolicyPlayback.Kind.entries) {
            val id = "wavpack-${kind.name.lowercase().replace('_', '-')}/software/1"
            store.writer().append("phase_started", "$id:start", JSONObject().put("planned_phase_id", id))
            val skipped = when { cancelled -> "cancelled_before_start"; !correctedControlPassed -> "corrected_control_not_qualified";
                kind == WavPackPolicyPlayback.Kind.READ_FAULT && !BuildConfig.DEBUG -> "debug_probe_unavailable"; else -> null }
            val outcome = if (skipped != null) JSONObject().put("status", "not_run").put("reason", skipped) else {
                val result = AtomicReference<JSONObject?>(); val done = CountDownLatch(1); val gate = Any(); var expired = false
                main.post {
                    val probe = WavPackPolicyPlayback(app, corpus, kind) { result.set(it); currentWavPackPolicy = null; done.countDown() }
                    synchronized(gate) { if (expired) { done.countDown(); return@post }; currentWavPackPolicy = probe; if (cancelled) probe.cancel() else probe.start() }
                }
                if (!done.await(40, TimeUnit.SECONDS)) {
                    synchronized(gate) { expired = true; currentWavPackPolicy?.cancel() }
                    if (!done.await(5, TimeUnit.SECONDS)) {
                        store.writer().append("phase_diagnostic", "$id:retirement-unresolved", JSONObject().put("planned_phase_id", id)
                            .put("primary_reason", "policy_timeout").put("lease_state", "unresolved")); store.materialize()
                        throw IllegalStateException("WavPack policy retirement unresolved")
                    }
                }
                result.get() ?: throw IllegalStateException("WavPack policy start timed out")
            }
            if (outcome.optString("status") == "unresolved") {
                store.writer().append("phase_diagnostic", "$id:retirement-unresolved", JSONObject().put("planned_phase_id", id)
                    .put("primary_reason", outcome.optString("reason")).put("lease_evidence", outcome)); store.materialize()
                throw IllegalStateException("WavPack policy retirement unresolved")
            }
            store.writer().append("phase_terminal", "$id:terminal", outcome.put("planned_phase_id", id)); store.materialize()
        }
        val wrongWvId = "wavpack-wrong-reference/software/1"
        store.writer().append("phase_started", "$wrongWvId:start", JSONObject().put("planned_phase_id", wrongWvId))
        val wrongWv = try { if (cancelled || !correctedControlPassed) null else runWrongReferenceNegative(
            corpus.cases.single { it.id == "wv-i16-corrected" }, corpus.wavPackAssets.getValue("i16-alternate.s32").readBytes()) }
        catch (error: Throwable) {
            store.writer().append("phase_diagnostic", "$wrongWvId:retirement-unresolved", JSONObject().put("planned_phase_id", wrongWvId)
                .put("primary_reason", error.javaClass.simpleName).put("lease_state", "unresolved")); store.materialize(); throw error
        }
        if (wrongWv != null && !wrongWv.first.retirementObserved) {
            store.writer().append("phase_diagnostic", "$wrongWvId:retirement-unresolved", JSONObject().put("planned_phase_id", wrongWvId)
                .put("primary_reason", wrongWv.first.reason).put("retirement_detail", wrongWv.first.retirementDetail)
                .put("native_evidence", wrongWv.first.nativeEvidence ?: JSONObject.NULL)); store.materialize()
            throw IllegalStateException("WavPack wrong-reference retirement unresolved")
        }
        val wrongWvPassed = wrongWv != null && wrongWv.first.reason == "native_full_reference_mismatch" &&
            wrongWv.first.releaseFailure == null && wrongWv.first.retirementObserved && !wrongWv.first.fullReferenceMatches
        store.writer().append("phase_terminal", "$wrongWvId:terminal", JSONObject().put("planned_phase_id", wrongWvId)
            .put("status", if (wrongWv == null) "not_run" else if (wrongWvPassed) "expected_rejection" else "failed")
            .put("reason", wrongWv?.first?.reason ?: if (cancelled) "cancelled_before_start" else "corrected_control_not_qualified")
            .put("wrong_reference_sha256", wrongWv?.second).put("native_evidence", wrongWv?.first?.nativeEvidence ?: JSONObject.NULL)); store.materialize()
        val mixedId = "wavpack-mixed-player/software/1"
        store.writer().append("phase_started", "$mixedId:start", JSONObject().put("planned_phase_id", mixedId))
        val mixed = if (cancelled || !correctedControlPassed) JSONObject().put("status", "not_run")
            .put("reason", if (cancelled) "cancelled_before_start" else "corrected_control_not_qualified") else {
            val result = AtomicReference<JSONObject?>(); val done = CountDownLatch(1); val gate = Any(); var expired = false
            main.post {
                val probe = WavPackMixedPlayback(app, corpus) { result.set(it); currentMixed = null; done.countDown() }
                synchronized(gate) { if (expired) { done.countDown(); return@post }; currentMixed = probe; if (cancelled) probe.cancel() else probe.start() }
            }
            if (!done.await(50, TimeUnit.SECONDS)) {
                synchronized(gate) { expired = true; currentMixed?.cancel() }
                if (!done.await(5, TimeUnit.SECONDS)) {
                    store.writer().append("phase_diagnostic", "$mixedId:retirement-unresolved", JSONObject().put("planned_phase_id", mixedId)
                        .put("primary_reason", "mixed_timeout").put("lease_state", "unresolved")); store.materialize()
                    throw IllegalStateException("Mixed Player retirement unresolved")
                }
            }
            result.get() ?: throw IllegalStateException("Mixed Player start timed out")
        }
        if (mixed.optString("status") == "unresolved") {
            store.writer().append("phase_diagnostic", "$mixedId:retirement-unresolved", JSONObject().put("planned_phase_id", mixedId)
                .put("primary_reason", mixed.optString("reason")).put("lease_evidence", mixed)); store.materialize()
            throw IllegalStateException("Mixed Player retirement unresolved")
        }
        store.writer().append("phase_terminal", "$mixedId:terminal", mixed.put("planned_phase_id", mixedId)); store.materialize()
        val trackerMixedId = "openmpt-mixed-player/software/1"
        store.writer().append("phase_started", "$trackerMixedId:start", JSONObject().put("planned_phase_id", trackerMixedId))
        val requiredTrackers = setOf("openmpt-mod", "openmpt-xm", "openmpt-it", "openmpt-ordinary", "openmpt-mod-repeat")
        val trackerMixed = if (cancelled || !pureWavPackPassed || !trackerControlsPassed.containsAll(requiredTrackers)) JSONObject().put("status", "not_run")
            .put("reason", if (cancelled) "cancelled_before_start" else "tracker_control_not_qualified") else {
            val result = AtomicReference<JSONObject?>(); val done = CountDownLatch(1); val gate = Any(); var expired = false
            main.post {
                val probe = WavPackMixedPlayback(app, corpus, trackerMix = true) { result.set(it); currentMixed = null; done.countDown() }
                synchronized(gate) { if (expired) { done.countDown(); return@post }; currentMixed = probe; if (cancelled) probe.cancel() else probe.start() }
            }
            if (!done.await(100, TimeUnit.SECONDS)) {
                synchronized(gate) { expired = true; currentMixed?.cancel() }
                if (!done.await(5, TimeUnit.SECONDS)) throw IllegalStateException("Tracker mixed Player retirement unresolved")
            }
            result.get() ?: throw IllegalStateException("Tracker mixed Player start timed out")
        }
        if (trackerMixed.optString("status") == "unresolved") {
            store.writer().append("phase_diagnostic", "$trackerMixedId:retirement-unresolved", JSONObject().put("planned_phase_id", trackerMixedId).put("lease_evidence", trackerMixed)); store.materialize()
            throw IllegalStateException("Tracker mixed Player retirement unresolved")
        }
        store.writer().append("phase_terminal", "$trackerMixedId:terminal", trackerMixed.put("planned_phase_id", trackerMixedId)); store.materialize()
        store.writer().append("run_terminal", "run_terminal", JSONObject().put("reason", if (cancelled) "cancelled" else "finished"))
        store.materialize()
        File(app.cacheDir, "file-format-${directory.name}").deleteRecursively()
        return store
    }
}
