package dev.usbdac.player

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SinglePeriodTimeline
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import dev.usbdac.media3.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(UnstableApi::class)
class NativeTerminalPositionTrackerTest {
    @Test fun resolvedPeriodTargetMustMatchTheCapturedSourceSeekExactly() {
        val id = MediaSource.MediaPeriodId("period", 1)
        val old = NativePcmOccurrence("run", "source", "queue", id, "track", 2, 0)
        for (resolvedTargetUs in listOf(85000L, 85332L)) {
            val tracker = NativeTerminalPositionTracker()
            tracker.select(id); tracker.bind(old, id, 4)
            val fence = tracker.invalidate()
            tracker.arm(tracker.prepareIntent(fence, resolvedTargetUs)!!)
            assertEquals(fence, tracker.claim(resolvedTargetUs, old, old.copy(seekGeneration = 3))!!)
            assertEquals(NativeSeekIntentOutcome.SOURCE_EPOCH_CLAIMED, tracker.disarm(fence))
        }
    }
    @Test fun firstEndedGetterUsesPublishedEndpointAndCurrentSelection() {
        val timeline = SinglePeriodTimeline(85333, true, false, false, null, MediaItem.EMPTY)
        val uid = timeline.getUidOfPeriod(0)
        val id = MediaSource.MediaPeriodId(uid, 7)
        val player = java.lang.reflect.Proxy.newProxyInstance(Player::class.java.classLoader, arrayOf(Player::class.java)) { _, method, _ ->
            when (method.name) {
                "getPlaybackState" -> Player.STATE_ENDED
                "isPlayingAd" -> false
                "getPlayerError" -> null
                "getCurrentTimeline" -> timeline
                "getCurrentPeriodIndex", "getCurrentMediaItemIndex" -> 0
                else -> throw AssertionError("Unexpected Player call: ${method.name}")
            }
        } as Player
        val tracker = NativeTerminalPositionTracker()
        val occurrence = NativePcmOccurrence("run", "source", "queue", id, "track", 2, 0)
        val endpoint = NativeFiniteEndpoint(4096, 48000, NativeEndpointAuthority.EXACT_SOURCE_LENGTH, occurrence)
        tracker.select(id)
        tracker.publish(NativePresentedTerminal(NativeTerminalPosition(occurrence, endpoint, null, true, true), id, 0, 1, 0))
        assertEquals(85L, tracker.cap(player, 97))
        tracker.invalidate(); assertEquals(97L, tracker.cap(player, 97))
    }
    @Test fun lateOldPublicationCannotReinstateAnInvalidatedTerminal() {
        val tracker = NativeTerminalPositionTracker()
        val id = MediaSource.MediaPeriodId("period", 5)
        val occurrence = NativePcmOccurrence("run", "source", "queue", id, "track", 2, 0)
        val endpoint = NativeFiniteEndpoint(4096, 48000, NativeEndpointAuthority.EXACT_SOURCE_LENGTH, occurrence)
        val position = NativeTerminalPosition(occurrence, endpoint, null, true, true)
        val old = NativePresentedTerminal(position, id, 0, 1, 0)
        tracker.publish(old); assertEquals(old, tracker.snapshot())
        tracker.invalidate(); tracker.publish(old); assertNull(tracker.snapshot())
    }
    @Test fun bracketClaimsOnlyMatchingEpochAndOldDisarmCannotClearNewerScope() {
        val tracker = NativeTerminalPositionTracker()
        val id = MediaSource.MediaPeriodId("period", 1)
        val old = NativePcmOccurrence("run", "source", "queue", id, "track", 2, 0)
        tracker.select(id); tracker.bind(old, id, 4)
        val a = tracker.invalidate(); val first = tracker.prepareIntent(a, 85332)!!; tracker.arm(first)
        val b = tracker.invalidate(); val second = tracker.prepareIntent(b, 85332)!!; tracker.arm(second)
        tracker.disarm(a)
        assertNull(tracker.claim(85331, old, old.copy(seekGeneration = 3)))
        tracker.arm(second)
        assertEquals(b, tracker.claim(85332, old, old.copy(seekGeneration = 3))!!)
        assertNull(tracker.claim(85332, old, old.copy(seekGeneration = 3)))
        assertEquals(NativeSeekIntentOutcome.SOURCE_EPOCH_CLAIMED, tracker.disarm(b))
    }
    @Test fun unchangedNoOpAliasesOnlyTheSameBindingAndMismatchedSeekDoesNot() {
        val tracker = NativeTerminalPositionTracker()
        val id = MediaSource.MediaPeriodId("period", 1)
        val old = NativePcmOccurrence("run", "source", "queue", id, "track", 2, 0)
        tracker.select(id); tracker.bind(old, id, 4)
        val noop = tracker.invalidate(); tracker.arm(tracker.prepareIntent(noop, 40000)!!)
        assertEquals(NativeSeekIntentOutcome.NO_SOURCE_RESET, tracker.disarm(noop))
        assertEquals(noop, tracker.eligibleFence(old, id, 4, null))
        val wrong = tracker.invalidate(); tracker.arm(tracker.prepareIntent(wrong, 40000)!!)
        assertNull(tracker.claim(40001, old, old.copy(seekGeneration = 3)))
        assertEquals(NativeSeekIntentOutcome.UNCORRELATED, tracker.disarm(wrong))
        assertNotEquals(wrong, tracker.eligibleFence(old, id, 4, null))
        val later = tracker.invalidate(); tracker.arm(tracker.prepareIntent(later, 40000)!!)
        tracker.unbind(); tracker.disarm(later)
        assertEquals(-1L, tracker.eligibleFence(old, id, 4, null))
    }
    @Test fun unobservedStreamResetCannotBeAliasedAsNoOp() {
        val tracker = NativeTerminalPositionTracker(); val id = MediaSource.MediaPeriodId("period", 1)
        val old = NativePcmOccurrence("run", "source", "queue", id, "track", 2, 0)
        var current = true
        tracker.select(id); tracker.bind(old, id, 4) { current }
        val fence = tracker.invalidate(); tracker.arm(tracker.prepareIntent(fence, 40000)!!)
        current = false; tracker.disarm(fence)
        assertNotEquals(fence, tracker.eligibleFence(old, id, 4, null))
    }
}
