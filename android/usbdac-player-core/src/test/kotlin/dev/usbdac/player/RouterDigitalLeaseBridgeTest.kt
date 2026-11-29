package dev.usbdac.player

import org.junit.Assert.*
import org.junit.Test

class RouterDigitalLeaseBridgeTest {
    @Test fun exactRetiringOpenBlocksSuccessorAndStaleReleaseCannotRetireIt() {
        val router = SinkLease(); val owner = requireNotNull(router.acquire())
        val bridge = RouterDigitalLeaseBridge(router); bridge.bind(owner)
        assertEquals(DigitalOutputLeaseAttempt.ACQUIRED, bridge.acquire(7, 10)); assertTrue(bridge.isCurrent(7, 10))
        bridge.beginRetirement(7, 10)
        assertTrue(bridge.isRetiring(7)); assertEquals(DigitalOutputLeaseAttempt.UNAVAILABLE, bridge.acquire(8, 12))
        assertFalse(bridge.isCurrent(7, 10)); assertEquals(DigitalOutputLeaseAttempt.WAITING_RETIREMENT, bridge.acquire(7, 11))
        bridge.onReleased(7, 9); assertEquals(DigitalOutputLeaseAttempt.WAITING_RETIREMENT, bridge.acquire(7, 11))
        bridge.onReleased(7, 10); assertEquals(DigitalOutputLeaseAttempt.ACQUIRED, bridge.acquire(7, 11))
        bridge.onReleased(7, 10); assertTrue(bridge.isCurrent(7, 11))
        router.beginRetirement(owner); router.sinkResetCompleted(owner)
        assertFalse(router.isRetired(owner))
        bridge.beginRetirement(7, 11); bridge.onReleased(7, 11)
        assertTrue(router.isRetired(owner)); bridge.unbind()
    }
    @Test fun unopenedAbandonReleasesReservationOnlyOnce() {
        val router = SinkLease(); val owner = requireNotNull(router.acquire())
        val bridge = RouterDigitalLeaseBridge(router); bridge.bind(owner)
        assertEquals(DigitalOutputLeaseAttempt.ACQUIRED, bridge.acquire(1, 1)); bridge.abandonUnopened(1, 1); bridge.abandonUnopened(1, 1)
        assertEquals(DigitalOutputLeaseAttempt.ACQUIRED, bridge.acquire(1, 2)); router.beginRetirement(owner); router.sinkResetCompleted(owner)
        assertFalse(router.isRetired(owner)); bridge.beginRetirement(1, 2); bridge.onReleased(1, 2)
        assertTrue(router.isRetired(owner))
    }
    @Test fun configureIdentityCannotBeReusedAcrossPeriodRevisionOrRetirement() {
        val router = SinkLease(); val owner = requireNotNull(router.acquire())
        val stream = java.lang.reflect.Proxy.newProxyInstance(javaClass.classLoader,
            arrayOf(androidx.media3.exoplayer.source.SampleStream::class.java)) { _, _, _ -> null } as androidx.media3.exoplayer.source.SampleStream
        val period = androidx.media3.exoplayer.source.MediaSource.MediaPeriodId("a", 3)
        val bridge = RouterDigitalLeaseBridge(router); bridge.bind(owner, stream, period)
        val format = androidx.media3.common.Format.Builder().setSampleMimeType("audio/raw").setSampleRate(48000)
            .setChannelCount(2).setPcmEncoding(androidx.media3.common.C.ENCODING_PCM_16BIT).build()
        val config = androidx.media3.exoplayer.audio.AudioSink.AudioSinkConfig.Builder(format).setMediaPeriodId(period).build()
        val first = requireNotNull(bridge.configure(config)); val second = requireNotNull(bridge.configure(config))
        assertFalse(bridge.isCurrentConfiguration(first)); assertTrue(bridge.isCurrentConfiguration(second))
        assertNull(bridge.configure(androidx.media3.exoplayer.audio.AudioSink.AudioSinkConfig.Builder(format)
            .setMediaPeriodId(period.copyWithWindowSequenceNumber(4)).build()))
        assertFalse(bridge.isOwnedConfiguration(second))
        val third = requireNotNull(bridge.configure(config))
        router.beginRetirement(owner)
        assertFalse(bridge.isCurrentConfiguration(third)); assertTrue(bridge.isOwnedConfiguration(third))
        router.sinkResetCompleted(owner); assertFalse(bridge.isOwnedConfiguration(third)); bridge.unbind()
    }
}
