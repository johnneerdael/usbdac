package dev.usbdac.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.source.SampleStream
import java.io.IOException
import java.nio.ByteBuffer

/** One encoded stream, retaining only complete clear reads before the first output. */
@OptIn(UnstableApi::class)
internal class ReplaySampleStream(private val upstream: SampleStream) : EncodedPcmOwnedStream, EncodedPcmOccurrenceStream, dev.usbdac.media3.NativeOccurrenceStream {
    private sealed interface Entry {
        data class FormatEntry(val format: Format, var session: androidx.media3.exoplayer.drm.DrmSession? = null) : Entry
        data class Sample(val bytes: ByteArray, val supplemental: ByteArray?, val timeUs: Long, val flags: Int,
                          val usacProof: UsacEncodedAccessUnitProof? = null, var eac3Proof: Eac3EncodedAccessUnitProof? = null,
                          var eac3Origin: Eac3OwnedOrigin? = null) : Entry
    }
    private val retained = ArrayList<Entry>()
    private var bytes = 0L
    private var firstTimeUs: Long? = null
    private var lastTimeUs: Long? = null
    private var currentFormat: Format? = null
    private var replayFormat: Format? = null
    private var cursor = -1
    private var eligible = true
    private var hasRestartSample = false
    private var sampleCount = 0
    private var sawEnd = false
    @Volatile private var sourceEpochValid = true
    private var lastUsacProof: UsacEncodedAccessUnitProof? = null
    private var lastEac3Proof: Eac3EncodedAccessUnitProof? = null
    private var lastEac3Origin: Eac3OwnedOrigin? = null
    private val sourceAuthority = (upstream as? EncodedPcmOwnedStream)?.encodedAuthority
    private val sourceReceipt = sourceAuthority?.receipt
    private val sourceConfiguration = (sourceAuthority as? UsacEncodedStreamAuthority)?.configurationIdentity
    private val initialSourcePosition = sourceAuthority?.ownsInitialPosition(upstream) == true
    private val eac3Checkpoint = (sourceAuthority as? Eac3EncodedStreamAuthority)?.captureInitialCheckpoint(upstream)
    private var eac3DeadlineNs = 0L
    private enum class Consumer { PLATFORM, PREPARATION, NATIVE, CLOSED }
    private var consumer = Consumer.PLATFORM
    private var preparingPrefix = false
    private var preparationStopped = false
    private var preparationReason: String? = null
    private var replaySession: androidx.media3.exoplayer.drm.DrmSession? = null
    private val unavailableReceipt = object : EncodedSourceReceipt {
        override val sourceKind = "unavailable"
        override val representationIdentity = "unavailable"
        override val generation = 0L
        override val clear = false
        override fun isCurrent() = false
    }
    private val unavailableAuthority = object : EncodedSourceStreamAuthority {
        override val receipt = unavailableReceipt
        override fun ownsStream(stream: SampleStream) = false
        override fun ownsInitialPosition(stream: SampleStream) = false
        override fun hasRequiredPreroll(format: Format) = false
    }
    private val proxiedAuthority: EncodedSourceStreamAuthority = when (val source = sourceAuthority) {
        is UsacEncodedStreamAuthority -> object : UsacEncodedStreamAuthority {
            override val receipt get() = sourceReceipt ?: unavailableReceipt
            override val configurationIdentity get() = sourceConfiguration ?: ""
            override fun immutableAudioSpecificConfig() = source.immutableAudioSpecificConfig()
            override fun guaranteesBoundedConsumption(maxAudioBytes: Int) = source.guaranteesBoundedConsumption(maxAudioBytes)
            override fun isWorkerEpochCurrent(generation: Long, representationIdentity: String, configurationIdentity: String) =
                sourceEpochValid && source.isWorkerEpochCurrent(generation, representationIdentity, configurationIdentity)
            override fun supportsUnprocessedPresentation() = source.supportsUnprocessedPresentation()
            override fun processingRequirement() = source.processingRequirement()
            override fun ownsStream(stream: SampleStream) = stream === this@ReplaySampleStream && sourceEpochValid &&
                source.receipt === sourceReceipt && source.configurationIdentity == sourceConfiguration && source.ownsStream(upstream)
            override fun ownsInitialPosition(stream: SampleStream) = stream === this@ReplaySampleStream && initialSourcePosition &&
                source.receipt === sourceReceipt && source.configurationIdentity == sourceConfiguration &&
                (if (sampleCount == 0 && !sawEnd && cursor < 0) source.ownsInitialPosition(upstream) else eligibleRestart(source))
            override fun hasRequiredPreroll(format: Format) = source.hasRequiredPreroll(format)
            override fun consumedUsacAccessUnit(stream: SampleStream): UsacEncodedAccessUnitProof? {
                if (stream !== this@ReplaySampleStream) return null
                val proof = lastUsacProof ?: return null
                lastUsacProof = null
                return proof.copy(sampleSha256 = proof.sampleSha256.copyOf())
            }
        }
        is Eac3EncodedStreamAuthority -> object : Eac3EncodedStreamAuthority {
            override val receipt get() = sourceReceipt ?: unavailableReceipt
            override fun ownsStream(stream: SampleStream) = stream === this@ReplaySampleStream && sourceEpochValid && source.receipt === sourceReceipt && source.ownsStream(upstream)
            override fun ownsInitialPosition(stream: SampleStream) = stream === this@ReplaySampleStream && initialSourcePosition &&
                source.receipt === sourceReceipt && sourceEpochValid && eligible && eac3Checkpoint?.isCurrent() == true &&
                (sampleCount == 0 && !sawEnd || retained.filterIsInstance<Entry.Sample>().firstOrNull { it.flags and C.BUFFER_FLAG_END_OF_STREAM == 0 }?.eac3Proof != null)
            override fun hasRequiredPreroll(format: Format) = source.hasRequiredPreroll(format)
            override fun captureInitialCheckpoint(stream: SampleStream) =
                eac3Checkpoint?.takeIf { stream === this@ReplaySampleStream && it.isCurrent() }
            override fun eac3Readiness(stream: SampleStream): Eac3SourceReadiness {
                val checkpoint = eac3Checkpoint
                if (stream !== this@ReplaySampleStream || checkpoint == null || !sourceEpochValid || !checkpoint.isCurrent())
                    return Eac3SourceReadiness.Unavailable(receipt.generation, preparationReason ?: "eac3_checkpoint_unavailable")
                preparationReason?.let { return Eac3SourceReadiness.Unavailable(checkpoint.sourceEpoch, it) }
                if (firstEac3AccessUnit(stream) != null) return Eac3SourceReadiness.Ready(checkpoint)
                if (eac3DeadlineNs == 0L) return Eac3SourceReadiness.Unavailable(checkpoint.sourceEpoch, "eac3_preparation_not_started")
                if (System.nanoTime() >= eac3DeadlineNs) return Eac3SourceReadiness.Unavailable(checkpoint.sourceEpoch, "eac3_first_group_deadline")
                return Eac3SourceReadiness.Waiting(checkpoint.sourceEpoch, Eac3WaitingReason.FIRST_COMPLETE_GROUP, eac3DeadlineNs)
            }
            override fun firstEac3AccessUnit(stream: SampleStream): Eac3FirstSample? =
                if (stream === this@ReplaySampleStream && eligible && initialSourcePosition && sourceEpochValid &&
                    source.receipt === sourceReceipt && source.ownsStream(upstream) && eac3Checkpoint?.isCurrent() == true)
                    retained.filterIsInstance<Entry.Sample>().firstOrNull { it.flags and C.BUFFER_FLAG_END_OF_STREAM == 0 }?.let { sample ->
                        sample.eac3Proof?.takeIf { sample.eac3Origin?.isActive() == true }?.let { Eac3FirstSample(sample.bytes.copyOf(), it) }
                    } else null
            override fun consumedEac3Origin(stream: SampleStream): Eac3OwnedOrigin? =
                if (stream === this@ReplaySampleStream) lastEac3Origin.also { lastEac3Origin = null } else null
            override fun consumedEac3AccessUnit(stream: SampleStream): Eac3EncodedAccessUnitProof? =
                if (stream === this@ReplaySampleStream && sourceEpochValid && source.ownsStream(upstream)) lastEac3Proof.also { lastEac3Proof = null } else null
        }
        null -> unavailableAuthority
        else -> object : EncodedSourceStreamAuthority {
            override val receipt get() = sourceReceipt ?: unavailableReceipt
            override fun ownsStream(stream: SampleStream) = stream === this@ReplaySampleStream && sourceEpochValid && source.receipt === sourceReceipt && source.ownsStream(upstream)
            override fun ownsInitialPosition(stream: SampleStream) = stream === this@ReplaySampleStream && initialSourcePosition && source.receipt === sourceReceipt
            override fun hasRequiredPreroll(format: Format) = source.hasRequiredPreroll(format)
        }
    }
    override val encodedAuthority: EncodedSourceStreamAuthority get() = proxiedAuthority
    override fun nativeOccurrence() = (upstream as? dev.usbdac.media3.NativeOccurrenceStream)?.nativeOccurrence()
    override fun encodedPcmOccurrence() = (upstream as? EncodedPcmOccurrenceStream)?.encodedPcmOccurrence()

    private fun eligibleRestart(source: UsacEncodedStreamAuthority): Boolean {
        val format = currentFormat ?: return false
        if (!source.hasRequiredPreroll(format)) return false
        val first = retained.filterIsInstance<Entry.Sample>().firstOrNull { it.flags and C.BUFFER_FLAG_END_OF_STREAM == 0 }
        return if (first == null) sampleCount == 0 && !sawEnd else first.usacProof?.let {
            it.complete && it.restartPoint && it.ordinal == 0L && it.sourceGeneration == source.receipt.generation &&
                it.representationIdentity == source.receipt.representationIdentity
        } == true
    }

    fun eac3PreparationDeadlineExpired(): Boolean = eac3DeadlineNs != 0L && System.nanoTime() >= eac3DeadlineNs
    /** Called only after the platform renderer and its read resources retire. */
    fun transferToEac3Preparation(): Boolean {
        if (consumer == Consumer.PLATFORM) consumer = Consumer.PREPARATION
        return consumer == Consumer.PREPARATION && sourceEpochValid
    }
    /** One playback-thread read under the preparation consumer token. */
    fun prepareEac3Step(maxOriginalSamples: Int, maxBytes: Int): Eac3SourceReadiness {
        if (consumer != Consumer.PREPARATION)
            return Eac3SourceReadiness.Unavailable(sourceReceipt?.generation ?: 0, "eac3_preparation_consumer_unavailable")
        val authority = proxiedAuthority as? Eac3EncodedStreamAuthority
            ?: return Eac3SourceReadiness.Unavailable(0, "eac3_source_authority_unavailable")
        if (eac3DeadlineNs == 0L) eac3DeadlineNs = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10)
        val before = authority.eac3Readiness(this)
        if (before !is Eac3SourceReadiness.Waiting || preparationStopped) return before
        val firstSample = retained.filterIsInstance<Entry.Sample>().firstOrNull { it.flags and C.BUFFER_FLAG_END_OF_STREAM == 0 }
        if (firstSample != null && firstSample.eac3Proof == null) {
            val source = sourceAuthority as? Eac3EncodedStreamAuthority
            val resolved = source?.resolvePendingEac3AccessUnit(upstream)
            if (resolved != null) {
                if (resolved.sampleTimeUs != firstSample.timeUs ||
                    !java.security.MessageDigest.isEqual(resolved.sampleSha256(), java.security.MessageDigest.getInstance("SHA-256").digest(firstSample.bytes))) {
                    preparationReason = "eac3_pending_sample_mismatch"
                } else {
                    val origin = source?.consumedEac3Origin(upstream) ?: Eac3OwnedOrigin.capture(resolved)
                    if (origin == null) preparationReason = "eac3_source_receipt_revoked"
                    else { firstSample.eac3Proof = resolved; firstSample.eac3Origin = origin }
                }
            }
            return authority.eac3Readiness(this)
        }
        if (maxOriginalSamples !in 1..10 || maxBytes !in 1..221184 || cursor >= 0 || sampleCount >= maxOriginalSamples || bytes > maxBytes ||
            retained.count { it is Entry.FormatEntry } >= 8) {
            preparationReason = "eac3_preparation_bounds"
            return authority.eac3Readiness(this)
        }
        val holder = FormatHolder()
        val buffer = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_DISABLED)
        buffer.data = ByteBuffer.allocateDirect((maxBytes - bytes.toInt()).coerceAtLeast(1))
        preparingPrefix = true
        val result = try { readData(holder, buffer, 0) } catch (_: RuntimeException) {
            preparationReason = "eac3_preparation_read_failed"
            preparationStopped = true
            C.RESULT_NOTHING_READ
        } finally { preparingPrefix = false }
        if (result == C.RESULT_BUFFER_READ && !buffer.isEndOfStream && (buffer.data?.position() ?: 0) > maxBytes)
            preparationReason = "eac3_preparation_bounds"
        if (result == C.RESULT_BUFFER_READ && buffer.isEndOfStream) preparationReason = "eac3_first_group_missing"
        return authority.eac3Readiness(this)
    }
    /** Retire only stale clear Format metadata at a source-issued protected transition.
     * A consumed clear AU needs its own delivery/drain authority and cannot be discarded. */
    fun prepareProtectedHandoff(): Boolean {
        if (retained.any { it is Entry.Sample }) return false
        val iterator = retained.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry is Entry.FormatEntry && entry.session == null && entry.format.drmInitData == null &&
                entry.format.cryptoType == C.CRYPTO_TYPE_NONE) iterator.remove()
        }
        bytes = 0; currentFormat = null; replayFormat = null; replaySession = null; cursor = -1
        preparationStopped = true; consumer = Consumer.PLATFORM
        if (retained.isNotEmpty()) cursor = 0
        return true
    }
    /** Transfer the preparation consumer token and deliver every retained event in order. */
    fun deliverPreparedPrefix() {
        preparationStopped = true; consumer = Consumer.PLATFORM
        if (retained.isNotEmpty() && cursor < 0) { cursor = 0; replayFormat = null }
    }

    private fun releaseRetained() {
        retained.filterIsInstance<Entry.FormatEntry>().forEach { it.session?.release(null); it.session = null }
        retained.filterIsInstance<Entry.Sample>().forEach { it.eac3Origin?.cancel(); it.eac3Origin = null; it.eac3Proof = null }
        lastEac3Origin?.cancel(); lastEac3Origin = null
        retained.clear(); bytes = 0; replaySession = null
    }
    fun invalidate() { invalidate(true) }
    private fun invalidate(sourceUnsafe: Boolean) {
        if (sourceUnsafe) sourceEpochValid = false
        if (preparingPrefix) {
            preparationReason = preparationReason ?: "eac3_preparation_source_revoked"
            preparationStopped = true
            return
        }
        eligible = false
        if (sourceUnsafe) consumer = Consumer.CLOSED
        releaseRetained()
        cursor = -1; lastUsacProof = null
    }
    /** Disable another attempt immediately, but finish replaying bytes already consumed upstream. */
    fun outputAccepted() {
        eligible = false
        if (cursor < 0 || cursor >= retained.size) invalidate(false)
    }
    /** Exact untouched start for a positively unavailable platform decoder. */
    fun canStartUntouched(admission: EncodedPcmAdmission.Accepted, authority: EncodedSourceStreamAuthority, format: Format): Boolean =
        eligible && sourceEpochValid && sampleCount == 0 && !sawEnd && cursor < 0 && initialSourcePosition &&
            authority === proxiedAuthority && admission.source === authority.receipt && admission.source.clear &&
            admission.source.isCurrent() && authority.ownsStream(this) && authority.ownsInitialPosition(this) &&
            authority.hasRequiredPreroll(format)
    fun canReplay(admission: EncodedPcmAdmission.Accepted? = null, untouched: EncodedSourceStreamAuthority? = null): Boolean {
        val authorityStream = if (untouched === proxiedAuthority) this else upstream
        if (!eligible || !sourceEpochValid || sourceAuthority?.receipt !== sourceReceipt ||
            (sourceAuthority is UsacEncodedStreamAuthority && sourceAuthority.configurationIdentity != sourceConfiguration) ||
            currentFormat == null || retained.isEmpty() || admission == null || untouched == null ||
            admission.source !== untouched.receipt || !admission.source.clear || !admission.source.isCurrent() ||
            !untouched.ownsStream(authorityStream)) return false
        if (untouched is UsacEncodedStreamAuthority)
            return untouched.hasRequiredPreroll(checkNotNull(currentFormat)) && initialSourcePosition && eligibleRestart(untouched)
        if (untouched is Eac3EncodedStreamAuthority && currentFormat?.sampleMimeType in setOf("audio/eac3", "audio/eac3-joc")) return initialSourcePosition && eac3Checkpoint?.isCurrent() == true &&
            retained.filterIsInstance<Entry.Sample>().firstOrNull { it.flags and C.BUFFER_FLAG_END_OF_STREAM == 0 }?.eac3Proof != null &&
            untouched.hasRequiredPreroll(checkNotNull(currentFormat))
        if (hasRestartSample) return initialSourcePosition && untouched.hasRequiredPreroll(checkNotNull(currentFormat))
        return sampleCount == 0 && !sawEnd &&
            untouched.ownsInitialPosition(authorityStream) && untouched.hasRequiredPreroll(checkNotNull(currentFormat))
    }
    fun beginReplay(admission: EncodedPcmAdmission.Accepted? = null, untouched: EncodedSourceStreamAuthority? = null): Boolean {
        if (!canReplay(admission, untouched)) return false
        cursor = 0; replayFormat = null
        if (untouched is Eac3EncodedStreamAuthority && currentFormat?.sampleMimeType in setOf("audio/eac3", "audio/eac3-joc")) consumer = Consumer.NATIVE
        return true
    }

    override fun isReady(): Boolean = if (cursor >= 0 && cursor < retained.size) true else upstream.isReady
    override fun maybeThrowError() {
        try { upstream.maybeThrowError() } catch (error: IOException) { invalidate(); throw error }
    }
    override fun getFlags(): Int = upstream.flags
    override fun skipData(positionUs: Long): Int {
        if (cursor >= 0 && cursor < retained.size) return 0
        val skipped = try { upstream.skipData(positionUs) } catch (error: RuntimeException) { invalidate(); throw error }
        if (skipped > 0) invalidate()
        return skipped
    }

    override fun readData(holder: FormatHolder, buffer: DecoderInputBuffer, readFlags: Int): Int {
        if (consumer == Consumer.CLOSED || (consumer == Consumer.PREPARATION && !preparingPrefix)) return C.RESULT_NOTHING_READ
        if (sourceAuthority != null && (sourceAuthority.receipt !== sourceReceipt ||
                (sourceAuthority is UsacEncodedStreamAuthority && sourceAuthority.configurationIdentity != sourceConfiguration))) invalidate()
        if (readFlags and SampleStream.FLAG_PEEK == 0) {
            lastUsacProof = null; lastEac3Proof = null
            lastEac3Origin?.cancel(); lastEac3Origin = null
        }
        if (cursor >= 0 && cursor < retained.size) return replay(holder, buffer, readFlags)
        if (cursor >= retained.size && cursor >= 0) {
            cursor = -1
            if (!eligible) releaseRetained()
        }
        val dataStart = buffer.data?.position() ?: 0
        val result = try { upstream.readData(holder, buffer, readFlags) }
            catch (error: RuntimeException) { invalidate(); throw error }
        if (preparingPrefix && result == C.RESULT_FORMAT_READ &&
            (holder.format == null || holder.drmSession != null || holder.format?.drmInitData != null ||
                holder.format?.cryptoType != C.CRYPTO_TYPE_NONE ||
                (currentFormat != null && holder.format != currentFormat))) {
            val format = holder.format
            if (format != null) {
                holder.drmSession?.acquire(null)
                retained.add(Entry.FormatEntry(format, holder.drmSession))
            }
            preparationReason = if (holder.drmSession != null || holder.format?.drmInitData != null ||
                holder.format?.cryptoType != C.CRYPTO_TYPE_NONE) "eac3_protected_format" else "eac3_format_changed"
            preparationStopped = true
            return result
        }
        if (readFlags and SampleStream.FLAG_PEEK != 0) {
            if ((result == C.RESULT_FORMAT_READ && (holder.format == null || holder.drmSession != null ||
                        holder.format?.drmInitData != null || holder.format?.cryptoType != C.CRYPTO_TYPE_NONE)) ||
                (result == C.RESULT_BUFFER_READ && !buffer.isEndOfStream && (buffer.isEncrypted || buffer.waitingForKeys))) invalidate()
            return result
        }
        if ((result == C.RESULT_FORMAT_READ && (holder.format == null || holder.drmSession != null ||
                    holder.format?.drmInitData != null || holder.format?.cryptoType != C.CRYPTO_TYPE_NONE)) ||
            (result == C.RESULT_BUFFER_READ && !buffer.isEndOfStream &&
                (buffer.isEncrypted || buffer.waitingForKeys || readFlags and SampleStream.FLAG_OMIT_SAMPLE_DATA != 0)))
            sourceEpochValid = false
        if (result == C.RESULT_FORMAT_READ && currentFormat != null && holder.format != currentFormat)
            sourceEpochValid = false
        val usac = sourceAuthority as? UsacEncodedStreamAuthority
        val proof = if (result == C.RESULT_BUFFER_READ && !buffer.isEndOfStream && !buffer.isEncrypted &&
            !buffer.waitingForKeys && readFlags and SampleStream.FLAG_OMIT_SAMPLE_DATA == 0 && usac != null) {
            val supplied = try { usac.consumedUsacAccessUnit(upstream) } catch (failure: RuntimeException) { invalidate(); throw failure }
            supplied?.takeIf { it.sampleSha256.size == 32 && it.representationIdentity.length in 1..256 }
                ?.let { it.copy(sampleSha256 = it.sampleSha256.copyOf()) }
        } else null
        lastUsacProof = proof
        val eac3 = sourceAuthority as? Eac3EncodedStreamAuthority
        val eac3Proof = if (result == C.RESULT_BUFFER_READ && !buffer.isEndOfStream && !buffer.isEncrypted &&
            !buffer.waitingForKeys && readFlags and SampleStream.FLAG_OMIT_SAMPLE_DATA == 0 && eac3 != null)
            eac3.consumedEac3AccessUnit(upstream) else null
        lastEac3Proof = eac3Proof
        if (!eligible) {
            if (consumer == Consumer.NATIVE && eac3Proof != null) {
                lastEac3Origin?.cancel(); lastEac3Origin = eac3?.consumedEac3Origin(upstream)
            }
            return result
        }
        if (result == C.RESULT_FORMAT_READ) {
            val format = holder.format
            if (format == null || holder.drmSession != null || format.drmInitData != null || format.cryptoType != C.CRYPTO_TYPE_NONE) invalidate()
            else if (retained.size >= 4096) invalidate()
            else {
                val configurationBytes = format.initializationData.fold(0L) { total, value ->
                    if (total > 8L * 1024 * 1024 - value.size) 8L * 1024 * 1024 + 1 else total + value.size
                }
                if (configurationBytes > 8L * 1024 * 1024 - bytes) { invalidate(); return result }
                val captured = format.buildUpon().setInitializationData(format.initializationData.map { it.copyOf() }).build()
                if (currentFormat != null && currentFormat != captured) { invalidate(); return result }
                currentFormat = captured; retained.add(Entry.FormatEntry(captured)); bytes += configurationBytes
            }
        } else if (result == C.RESULT_BUFFER_READ) {
            if (buffer.isEndOfStream) {
                sawEnd = true
                if (retained.size >= 4096) invalidate() else retained.add(Entry.Sample(ByteArray(0), null, buffer.timeUs, C.BUFFER_FLAG_END_OF_STREAM))
            } else if (buffer.isEncrypted || buffer.waitingForKeys || readFlags and SampleStream.FLAG_OMIT_SAMPLE_DATA != 0 || currentFormat == null) invalidate()
            else {
                val dataSize = writtenSize(buffer.data, dataStart) ?: run { invalidate(); return result }
                val supplementalSize = if (buffer.hasSupplementalData()) writtenSize(buffer.supplementalData, 0) ?: run { invalidate(); return result } else 0
                val first = firstTimeUs ?: buffer.timeUs.also { firstTimeUs = it }
                val span = try { Math.subtractExact(buffer.timeUs, first) } catch (_: ArithmeticException) { invalidate(); return result }
                val proofBytes = proof?.let { 128L + it.sampleSha256.size + it.representationIdentity.length * 2L } ?: 0L
                if (span !in 0..2_000_000 || dataSize.toLong() + supplementalSize + proofBytes > 8L * 1024 * 1024 - bytes || retained.size >= 4096) {
                    invalidate(); return result
                }
                if (lastTimeUs != null && buffer.timeUs < checkNotNull(lastTimeUs)) { invalidate(); return result }
                val data = checkNotNull(copyWritten(buffer.data, dataStart))
                val supplemental = if (buffer.hasSupplementalData()) checkNotNull(copyWritten(buffer.supplementalData, 0)) else null
                lastTimeUs = buffer.timeUs
                val flags = flags(buffer)
                if (sampleCount == 0 && buffer.isKeyFrame) hasRestartSample = true
                sampleCount++
                if (usac != null && proof == null) { invalidate(); return result }
                val origin = if (eac3Proof != null) eac3?.consumedEac3Origin(upstream) ?: Eac3OwnedOrigin.capture(eac3Proof) else null
                if (eac3Proof != null && origin == null) { invalidate(); return result }
                val entry = Entry.Sample(data, supplemental, buffer.timeUs, flags, proof, eac3Proof, origin)
                retained.add(entry)
                if (consumer == Consumer.NATIVE && origin != null) {
                    lastEac3Origin?.cancel(); lastEac3Origin = origin; entry.eac3Origin = null
                }
                bytes += data.size + (supplemental?.size ?: 0) + proofBytes
            }
        }
        return result
    }

    private fun replay(holder: FormatHolder, buffer: DecoderInputBuffer, readFlags: Int): Int {
        val entry = retained[cursor]
        if (entry is Entry.FormatEntry || (readFlags and SampleStream.FLAG_REQUIRE_FORMAT != 0 &&
                entry is Entry.Sample && entry.flags and C.BUFFER_FLAG_END_OF_STREAM == 0 && replayFormat != null)) {
            val format = if (entry is Entry.FormatEntry) entry.format else checkNotNull(replayFormat)
            holder.clear(); holder.format = format; holder.drmSession = (entry as? Entry.FormatEntry)?.session ?: replaySession
            if (entry is Entry.FormatEntry && readFlags and SampleStream.FLAG_PEEK == 0) {
                cursor++; replayFormat = format
                replaySession = entry.session
            }
            return C.RESULT_FORMAT_READ
        }
        val sample = entry as Entry.Sample
        buffer.clear(); buffer.timeUs = sample.timeUs; buffer.setFlags(sample.flags)
        if (sample.flags and C.BUFFER_FLAG_END_OF_STREAM == 0 && readFlags and SampleStream.FLAG_OMIT_SAMPLE_DATA == 0) {
            buffer.ensureSpaceForWrite(sample.bytes.size); checkNotNull(buffer.data).put(sample.bytes)
            sample.supplemental?.let { value -> buffer.resetSupplementalData(value.size); checkNotNull(buffer.supplementalData).put(value) }
        }
        if (readFlags and SampleStream.FLAG_PEEK == 0) {
            lastEac3Proof = if (readFlags and SampleStream.FLAG_OMIT_SAMPLE_DATA == 0) sample.eac3Proof else null
            if (readFlags and SampleStream.FLAG_OMIT_SAMPLE_DATA == 0) {
                lastEac3Origin?.cancel(); lastEac3Origin = sample.eac3Origin; sample.eac3Origin = null
            }
            lastUsacProof = if (readFlags and SampleStream.FLAG_OMIT_SAMPLE_DATA == 0) sample.usacProof?.let {
                it.copy(sampleSha256 = it.sampleSha256.copyOf())
            } else null
            if (readFlags and SampleStream.FLAG_OMIT_SAMPLE_DATA != 0 && sample.flags and C.BUFFER_FLAG_END_OF_STREAM == 0) {
                eligible = false; sourceEpochValid = false
            }
            cursor++
            if (!eligible && cursor >= retained.size) { releaseRetained(); cursor = -1 }
        }
        return C.RESULT_BUFFER_READ
    }

    private fun copyWritten(buffer: ByteBuffer?, start: Int): ByteArray? {
        val source = buffer?.duplicate() ?: return null
        if (start < 0 || source.position() < start) return null
        source.limit(source.position()); source.position(start)
        return ByteArray(source.remaining()).also(source::get)
    }
    private fun writtenSize(buffer: ByteBuffer?, start: Int): Int? {
        if (buffer == null || start < 0 || buffer.position() < start) return null
        return buffer.position() - start
    }

    private fun flags(buffer: DecoderInputBuffer): Int {
        var result = 0
        if (buffer.isKeyFrame) result = result or C.BUFFER_FLAG_KEY_FRAME
        if (buffer.isFirstSample) result = result or C.BUFFER_FLAG_FIRST_SAMPLE
        if (buffer.isLastSample) result = result or C.BUFFER_FLAG_LAST_SAMPLE
        if (buffer.notDependedOn()) result = result or C.BUFFER_FLAG_NOT_DEPENDED_ON
        if (buffer.hasSupplementalData()) result = result or C.BUFFER_FLAG_HAS_SUPPLEMENTAL_DATA
        return result
    }
}
