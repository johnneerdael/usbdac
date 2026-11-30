package dev.usbdac.player.iec

/** No initializer loads JNI. The core-authorized, first-AU-qualified worker is the sole caller. */
internal object IecNative {
    external fun create(generation: Long): Long
    external fun offer(handle: Long, generation: Long, codec: Int, bytes: ByteArray, auId: Long, ptsUs: Long,
        occurrence: String, track: String, revision: Long): Int
    external fun pollBytes(handle: Long): ByteArray?
    external fun pollMeta(handle: Long): LongArray?
    external fun ack(handle: Long, generation: Long, burstId: Long): Int
    external fun finish(handle: Long): Int
    external fun close(handle: Long)
}
internal enum class NativePackerStatus {
    ACCEPTED, BACKPRESSURE, STALE_GENERATION, NOT_ADMITTED, INCOMPLETE_AU, INVALID_HEADER, WRONG_CODEC,
    UNSUPPORTED_RATE, UNQUALIFIED_PROFILE, DISCONTINUITY, OVERSIZE, CLOSED, NOT_FOUND, INCOMPLETE_EOS, DRAINED, PENDING;
    companion object { fun from(code: Int): NativePackerStatus = entries.getOrNull(code) ?: error("Unknown native IEC status: $code") }
}
internal data class OutstandingNative(val bursts: Int, val sourceBytes: Long, val carrierBytes: Long)
internal data class PackedBurst(val bytes: ByteArray, val generation: Long, val id: Long,
    val auId: Long, val sourceBytes: Long, val ptsUs: Long)
internal interface IecPackerBackend : AutoCloseable {
    fun offer(au: QualifiedAu, canonicalPtsUs: Long): NativePackerStatus
    fun poll(): PackedBurst?
    fun ack(burst: PackedBurst): Boolean
    fun outstanding(): OutstandingNative
    fun finish(): NativePackerStatus
}
/** Worker-owned JNI state. No handle escapes, and close is serialized with every operation. */
internal class IecPackerSession private constructor(private var handle: Long, private val generation: Long) : IecPackerBackend {
    private data class Owned(val auId: Long, val sourceBytes: Int, val carrierBytes: Int)
    private val outstanding=ArrayDeque<Owned>()
    @Synchronized override fun offer(au: QualifiedAu, canonicalPtsUs: Long): NativePackerStatus {
        check(handle!=0L && au.generation==generation)
        val bytes=au.copyPayload()
        val actual=java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
        check(actual==au.sha256) { "Qualified source bytes changed" }
        val status=NativePackerStatus.from(IecNative.offer(handle,generation,if(au.codec==dev.usbdac.player.IecCodec.AC3) 0 else 1,
            bytes,au.sampleIndex,canonicalPtsUs,au.occurrence.opaqueToken,au.occurrence.nativeTrackToken,au.occurrence.formatRevision))
        if(status==NativePackerStatus.ACCEPTED) outstanding.addLast(Owned(au.sampleIndex,bytes.size,if(au.codec==dev.usbdac.player.IecCodec.AC3) 6144 else 24576))
        return status
    }
    @Synchronized override fun poll(): PackedBurst? {
        check(handle!=0L)
        val meta=IecNative.pollMeta(handle) ?: return null
        val bytes=checkNotNull(IecNative.pollBytes(handle))
        check(meta.size==6 && meta[0]==generation && meta[5]==1_000_000L)
        return PackedBurst(bytes,meta[0],meta[1],meta[2],meta[3],meta[4])
    }
    @Synchronized override fun ack(burst: PackedBurst): Boolean {
        if(handle==0L || burst.generation!=generation || outstanding.firstOrNull()?.auId!=burst.auId) return false
        if(NativePackerStatus.from(IecNative.ack(handle,generation,burst.id))!=NativePackerStatus.ACCEPTED) return false
        outstanding.removeFirst(); return true
    }
    @Synchronized override fun outstanding(): OutstandingNative = OutstandingNative(outstanding.size,
        outstanding.sumOf { it.sourceBytes.toLong() },outstanding.sumOf { it.carrierBytes.toLong() })
    @Synchronized override fun finish(): NativePackerStatus { check(handle!=0L); return NativePackerStatus.from(IecNative.finish(handle)) }
    @Synchronized override fun close() { if(handle!=0L) { IecNative.close(handle); handle=0 } }
    companion object {
        /** Must be invoked only after core authorization and the first qualified immutable AU. */
        fun open(authorization: dev.usbdac.player.IecAuthorization, binding: dev.usbdac.player.IecFirstAuBinding,
            first: QualifiedAu, expectedGeneration: Long, audit: IecFactoryAudit): IecPackerSession {
            check(authorization.refreshForOpen()) { "IEC live route facts changed" }
            val nowMs=android.os.SystemClock.elapsedRealtime()
            check(first.generation==expectedGeneration && binding.matches(authorization,first.sourceFacts(),nowMs) && authorization.codec==first.codec) { "IEC authorization expired or codec mismatched" }
            val bytes=first.copyPayload()
            val digest=java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
            check(digest==first.sha256) { "Qualified first AU mismatch" }
            // Read monotonic time immediately before the only load entry point.
            check(binding.matches(authorization,first.sourceFacts(),android.os.SystemClock.elapsedRealtime())) { "First AU authority expired" }
            audit.beforeNative()
            System.loadLibrary("usbdac_iec_android")
            check(binding.matches(authorization,first.sourceFacts(),android.os.SystemClock.elapsedRealtime())) { "IEC authorization changed during load" }
            val handle=IecNative.create(first.generation)
            check(handle!=0L) { "IEC packer unavailable" }
            return IecPackerSession(handle,first.generation)
        }
    }
}
