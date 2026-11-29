package dev.usbdac.formats.essential

import androidx.media3.common.Format
import androidx.media3.exoplayer.source.SampleStream
import dev.usbdac.media3.NativeOccurrenceStream
import java.io.IOException

internal interface NativeQueueStream : SampleStream, NativeOccurrenceStream {
    fun trackFormat(): Format
    fun generation(): Long
    fun reset(): Long
    fun awaitChange(token: Long, timeoutMs: Long)
    fun end(token: Long)
    fun fail(token: Long, error: IOException)
    fun close()
}
