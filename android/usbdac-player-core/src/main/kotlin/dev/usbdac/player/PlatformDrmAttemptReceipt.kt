package dev.usbdac.player

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.drm.ExoMediaDrm
import androidx.media3.exoplayer.drm.MediaDrmCallback
import java.util.UUID
import java.io.IOException

/** Actual SDK-created manager/CDM lifecycle for one source attempt. */
@OptIn(UnstableApi::class)
internal class PlatformDrmAttemptReceipt {
    enum class Preference { NOT_REQUESTED, APPLIED, REFUSED }
    data class Snapshot(val preference: Preference, val cdmOpen: Int, val liveSessions: Int,
        val callbacks: Int, val released: Boolean, val failed: Boolean)
    private class SessionId(bytes: ByteArray) {
        private val value = bytes.copyOf()
        override fun equals(other: Any?): Boolean = other is SessionId && value.contentEquals(other.value)
        override fun hashCode(): Int = value.contentHashCode()
    }
    private val sessions = HashSet<SessionId>()
    private var preference = Preference.NOT_REQUESTED
    private var cdms = 0
    private var callbacks = 0
    private var failed = false
    private var everCdm = false
    private var callbackAdmissionSealed = false
    private val mutableState = kotlinx.coroutines.flow.MutableStateFlow(Snapshot(Preference.NOT_REQUESTED, 0, 0, 0, false, false))
    val state: kotlinx.coroutines.flow.StateFlow<Snapshot> = mutableState
    private fun changed() { mutableState.value = snapshot() }
    @Synchronized fun preference(value: Preference) { preference = value; changed() }
    @Synchronized fun openedCdm() {
        if (callbackAdmissionSealed) { failed = true; callbackAdmissionSealed = false }
        cdms = Math.addExact(cdms, 1); everCdm = true; changed()
    }
    @Synchronized fun releasedCdm(success: Boolean) {
        if (!success || cdms <= 0) failed = true else cdms--
        if (success && cdms == 0 && sessions.isEmpty()) callbackAdmissionSealed = true
        changed()
    }
    @Synchronized fun openedSession(id: ByteArray) { if (!sessions.add(SessionId(id))) failed = true; changed() }
    @Synchronized fun closedSession(id: ByteArray, success: Boolean) {
        if (!success || !sessions.remove(SessionId(id))) failed = true
        if (success && everCdm && cdms == 0 && sessions.isEmpty()) callbackAdmissionSealed = true
        changed()
    }
    @Synchronized fun callbackStarted(): Boolean {
        if (callbackAdmissionSealed) return false
        callbacks = Math.addExact(callbacks, 1)
        changed()
        return true
    }
    @Synchronized fun callbackFinished() { if (callbacks <= 0) failed = true else callbacks--; changed() }
    @Synchronized fun snapshot(): Snapshot = Snapshot(preference, cdms, sessions.size, callbacks,
        everCdm && cdms == 0 && sessions.isEmpty() && callbacks == 0 && callbackAdmissionSealed && !failed, failed)
}

/** Forwards the real platform CDM while observing actual session and object release. */
@OptIn(UnstableApi::class)
internal class ObservedPlatformMediaDrm(private val delegate: ExoMediaDrm, private val receipt: PlatformDrmAttemptReceipt) : ExoMediaDrm by delegate {
    init { receipt.openedCdm() }
    override fun openSession(): ByteArray = delegate.openSession().also(receipt::openedSession)
    override fun closeSession(sessionId: ByteArray) {
        var success = false
        try { delegate.closeSession(sessionId); success = true }
        finally { receipt.closedSession(sessionId, success) }
    }
    override fun acquire() { delegate.acquire(); receipt.openedCdm() }
    override fun release() {
        var success = false
        try { delegate.release(); success = true }
        finally { receipt.releasedCdm(success) }
    }
}

/** Callback data stays with Media3; only in-flight work is observed. */
@OptIn(UnstableApi::class)
internal class ObservedPlatformDrmCallback(private val delegate: MediaDrmCallback, private val receipt: PlatformDrmAttemptReceipt) : MediaDrmCallback {
    override fun executeProvisionRequest(uuid: UUID, request: ExoMediaDrm.ProvisionRequest): MediaDrmCallback.Response {
        if (!receipt.callbackStarted()) throw IOException("DRM attempt is retired")
        return try { delegate.executeProvisionRequest(uuid, request) } finally { receipt.callbackFinished() }
    }
    override fun executeKeyRequest(uuid: UUID, request: ExoMediaDrm.KeyRequest): MediaDrmCallback.Response {
        if (!receipt.callbackStarted()) throw IOException("DRM attempt is retired")
        return try { delegate.executeKeyRequest(uuid, request) } finally { receipt.callbackFinished() }
    }
}
