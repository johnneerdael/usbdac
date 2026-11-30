package dev.usbdac.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import java.lang.reflect.Proxy
import org.junit.Assert.*
import org.junit.Test

@OptIn(UnstableApi::class)
class AdmittedMediaPeriodTest {
    @Test fun retainedChildStreamRetainsWrapperIdentity() {
        val childStream = object : SampleStream {
            override fun isReady() = true
            override fun maybeThrowError() = Unit
            override fun readData(holder: FormatHolder, buffer: DecoderInputBuffer, readFlags: Int) = C.RESULT_NOTHING_READ
            override fun skipData(positionUs: Long) = 0
        }
        var calls = 0
        val child = Proxy.newProxyInstance(MediaPeriod::class.java.classLoader, arrayOf(MediaPeriod::class.java)) { _, method, args ->
            if (method.name == "selectTracks") {
                @Suppress("UNCHECKED_CAST") val streams = args[2] as Array<SampleStream?>
                if (calls++ == 0) streams[0] = childStream else assertSame(childStream, streams[0])
                0L
            } else error("unexpected ${method.name}")
        } as MediaPeriod
        val period = AdmittedMediaPeriod(child)
        val streams = arrayOfNulls<SampleStream>(1)
        val selections = arrayOfNulls<ExoTrackSelection>(1)
        period.selectTracks(selections, booleanArrayOf(false), streams, BooleanArray(1), 0)
        val first = streams[0]
        period.selectTracks(selections, booleanArrayOf(true), streams, BooleanArray(1), 0)
        assertSame(first, streams[0])
    }
}
