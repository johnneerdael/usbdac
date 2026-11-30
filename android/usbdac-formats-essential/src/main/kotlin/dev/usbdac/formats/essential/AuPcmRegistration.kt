package dev.usbdac.formats.essential

import java.io.IOException

/** Bounded Sun AU linear PCM over the same stable owner and normalized PCM lane. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class AuPcmRegistration : NativeAudioBackendRegistration, NativeHostBackendRegistration {
    override val id = "au-pcm"
    override fun recognizes(prefix: ByteArray) = prefix.size >= 4 && String(prefix, 0, 4, Charsets.US_ASCII) == ".snd"
    override fun requiredPrefixBytes(prefix: ByteArray): Int = if (recognizes(prefix)) AiffAuStreamProbe.requiredAu(prefix) else prefix.size
    override fun prepareHost(request: NativeHostBackendRequest): PreparedNativeAudioInput {
        val prefix = request.prefix(); val length = request.input.size()
        val cursor = ContainerHeaderCursor(if (length >= 0) length else Long.MAX_VALUE, { position, destination, offset, count ->
            if (position < 0 || position > prefix.size || count.toLong() > prefix.size - position) -1
            else { prefix.copyInto(destination, offset, position.toInt(), position.toInt() + count); count }
        }, { if (request.input.isCancelled()) throw IOException("AU source cancelled") },
            { android.os.SystemClock.elapsedRealtime() }, android.os.SystemClock.elapsedRealtime() + 2000)
        val e = AuHeaderScan.inspect(cursor, unknownLength = length < 0)
        return AiffAuStreamInput(request.input, prefix, e.compression, e.channels, e.bits, e.rate, e.frames,
            e.dataOffset, e.dataBytes, null, "au-pcm", "audio/basic", "AU")
    }
    override fun inspect(request: NativeBackendRequest): NativeBackendInspection {
        val prepared = prepare(request)
        return object : NativeBackendInspection {
            private var value: PreparedNativeAudioInput? = prepared
            override fun commit(): PreparedNativeAudioInput = checkNotNull(value).also { value = null }
            override fun close() { value?.close(); value = null }
        }
    }
    override fun prepare(request: NativeBackendRequest): PreparedNativeAudioInput {
        val owner = request.input; val receipt = owner.resourceReceipt(); val now = { android.os.SystemClock.elapsedRealtime() }; val deadline = now() + 2000
        fun active() {
            if (request.cancelled() || owner.isCancelled()) throw IOException("AU preflight cancelled")
            owner.validateIdentity(); if (owner.resourceReceipt() != receipt) throw SourceChangedException("AU owner changed")
        }
        val cursor = ContainerHeaderCursor(owner.grantedLength(), owner::readAt, ::active, now, deadline)
        active(); val source = AuHeaderScan.inspect(cursor)
        if (source.companded && source.unknownDeclaredSize) throw NativeBackendFailure("profile_unqualified", false)
        val evidence = AiffHeaderScan.Evidence(source.compression, source.channels, source.bits, source.rate,
            checkNotNull(source.frames), source.dataOffset, checkNotNull(source.dataBytes), 0)
        cursor.verifyRawEvidence(deadline, admission = true); active()
        val verify = { active(); cursor.verifyRawEvidence(); active() }
        return if (source.companded) AiffImaInput(owner, evidence, request.cancelled, verify, "au", id, "audio/basic")
        else AiffPcmInput(owner, evidence, request.cancelled, verify, id, "audio/basic", "AU")
    }
}
