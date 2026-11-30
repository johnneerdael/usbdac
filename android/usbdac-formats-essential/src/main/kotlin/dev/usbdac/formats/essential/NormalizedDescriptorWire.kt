package dev.usbdac.formats.essential

import dev.usbdac.media3.NativePcmNumericKind
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/** Private bounded metadata; samples continue through the protected MediaPeriod wrapper. */
internal object NormalizedDescriptorWire {
    fun encode(d: NativeBackendDescriptor, dynamicConfirmed: Boolean = false): ByteArray = ByteArrayOutputStream().also { bytes ->
        DataOutputStream(bytes).use { out ->
            require(!dynamicConfirmed || (!d.deferredFormat && d.pcmLayout != null))
            out.writeInt(if (d.deferredFormat) 0x4e504334 else if (dynamicConfirmed) 0x4e504335 else if (d.pcmLayout == null) 0x4e504332 else 0x4e504333); out.writeUTF(d.backendId); out.writeUTF(d.codec); out.writeUTF(d.sourceMime)
            out.writeInt(d.sampleRate); out.writeInt(d.channels); out.writeInt(d.validBits); out.writeLong(d.totalFrames)
            out.writeInt(if (d.numericKind == NativePcmNumericKind.SIGNED_MSB_INT32) 1 else 2); out.writeBoolean(d.floatNormExp != null); d.floatNormExp?.let(out::writeInt)
            out.writeBoolean(d.normalizationApplied); out.writeUTF(d.fidelity); out.writeUTF(d.layoutEvidence); out.writeInt(d.nativeMode)
            out.writeInt(d.channelIdentities.size); d.channelIdentities.forEach(out::writeInt)
            out.writeBoolean(d.associationId != null); d.associationId?.let(out::writeUTF)
            when (val length = d.length) {
                is NativeBackendLength.ExactKnown -> { out.writeInt(1); out.writeLong(length.frames) }
                is NativeBackendLength.RenderBounded -> { out.writeInt(2); out.writeLong(length.maxFrames); out.writeBoolean(length.estimatedDurationUs != null); length.estimatedDurationUs?.let(out::writeLong) }
            }
            out.writeUTF(d.origin); out.writeBoolean(d.sourcePrecisionBits != null); d.sourcePrecisionBits?.let(out::writeInt)
            out.writeBoolean(d.engineVersion != null); d.engineVersion?.let(out::writeUTF)
            out.writeBoolean(d.settingsIdentity != null); d.settingsIdentity?.let(out::writeUTF); out.writeUTF(d.seekMethod); out.writeBoolean(d.requiresActivation)
            out.writeInt(d.sourceTracks ?: -1); out.writeInt(d.sourceSampleCount ?: -1); out.writeBoolean(d.sourceTitle != null); d.sourceTitle?.let(out::writeUTF)
            out.writeInt(when (d.drainRole) { dev.usbdac.media3.NativeDrainRole.NONE -> 0; dev.usbdac.media3.NativeDrainRole.VERIFIED_INTEGER_PREDECESSOR -> 1; dev.usbdac.media3.NativeDrainRole.DEFERRED_PLAIN_TRACKER -> 2 })
            d.pcmLayout?.let { layout -> out.writeUTF(layout.evidence.name); out.writeLong(layout.descriptorRevision); out.writeInt(layout.orderedChannels.size); layout.orderedChannels.forEach { out.writeUTF(it.position.name) } }
        }
    }.toByteArray().also { require(it.size <= 4096) }

    fun decode(bytes: ByteArray): NativeBackendDescriptor {
        if (bytes.size !in 1..4096) throw NativeFormatException("Normalized descriptor size")
        try {
            val input = DataInputStream(ByteArrayInputStream(bytes))
            val magic = input.readInt(); if (magic !in 0x4e504332..0x4e504335) throw NativeFormatException("Normalized descriptor version")
            val deferred = magic == 0x4e504334
            val typed = magic == 0x4e504333 || magic == 0x4e504335
            val id = input.readUTF(); val codec = input.readUTF(); val mime = input.readUTF()
            val rate = input.readInt(); val channels = input.readInt(); val bits = input.readInt(); val frames = input.readLong()
            val kind = when (input.readInt()) { 1 -> NativePcmNumericKind.SIGNED_MSB_INT32; 2 -> NativePcmNumericKind.IEEE_FLOAT32; else -> throw NativeFormatException("Normalized numeric kind") }
            val norm = if (input.readBoolean()) input.readInt() else null
            val applied = input.readBoolean(); val fidelity = input.readUTF(); val layout = input.readUTF(); val mode = input.readInt()
            val count = input.readInt(); if (count !in 0..2 || (!typed && !deferred && count == 0) || ((typed || deferred) && count != 0)) throw NativeFormatException("Normalized layout")
            val identities = List(count) { input.readInt() }
            val associationId = if (input.readBoolean()) input.readUTF() else null
            val length = when (input.readInt()) {
                1 -> NativeBackendLength.ExactKnown(input.readLong())
                2 -> { val max = input.readLong(); val estimate = if (input.readBoolean()) input.readLong() else null; NativeBackendLength.RenderBounded(max, estimate) }
                else -> throw NativeFormatException("Normalized length kind")
            }
            val origin = input.readUTF(); val precision = if (input.readBoolean()) input.readInt() else null
            val version = if (input.readBoolean()) input.readUTF() else null
            val settings = if (input.readBoolean()) input.readUTF() else null; val seek = input.readUTF(); val activation = input.readBoolean()
            val tracks = input.readInt().let { if (it == -1) null else it }; val samples = input.readInt().let { if (it == -1) null else it }
            val title = if (input.readBoolean()) input.readUTF() else null
            val drainRole = when (input.readInt()) { 0 -> dev.usbdac.media3.NativeDrainRole.NONE; 1 -> dev.usbdac.media3.NativeDrainRole.VERIFIED_INTEGER_PREDECESSOR; 2 -> dev.usbdac.media3.NativeDrainRole.DEFERRED_PLAIN_TRACKER; else -> throw NativeFormatException("Invalid drain role") }
            val pcmLayout = if (typed) {
                val evidence = dev.usbdac.media3.PcmLayoutEvidence.valueOf(input.readUTF())
                val revision = input.readLong(); val size = input.readInt()
                if (size !in 1..(if (evidence == dev.usbdac.media3.PcmLayoutEvidence.EAC3_PRESENTATION) 16 else 8))
                    throw NativeFormatException("Typed PCM channel count")
                dev.usbdac.media3.PcmLayoutDescriptor(List(size) { i -> dev.usbdac.CaptureChannel(i, dev.usbdac.CaptureChannelPosition.valueOf(input.readUTF())) }, evidence, revision)
            } else null
            if (input.available() != 0) throw NativeFormatException("Trailing normalized descriptor")
            return NativeBackendDescriptor(id, codec, mime, rate, channels, bits, frames, kind, norm, applied, fidelity, layout, mode, identities, associationId,
                length, origin, precision, version, settings, seek, activation, tracks, samples, title, drainRole, pcmLayout, deferred)
        } catch (e: NativeFormatException) { throw e }
        catch (_: Exception) { throw NativeFormatException("Invalid normalized descriptor") }
    }

    fun isDynamicConfirmed(bytes: ByteArray): Boolean = bytes.size >= 4 &&
        ByteArrayInputStream(bytes).let { DataInputStream(it).readInt() == 0x4e504335 }
}
