@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.usbdac.media3

import dev.usbdac.PlayerPcmProcessReceipt
import dev.usbdac.PlayerPcmTransformFrontier

/** Playback-owned bounded prefix fences. Call returned notifications outside owner locks. */
internal class PlayerPcmOriginTracker(private val ledgerEpoch: Long) {
    private data class Fence(val offer: PlayerPcmOriginOffer, val transfer: PlayerPcmOriginTransfer,
        val converterGeneration: Long, val inputEnd: Long, val settle: () -> Unit, var watermark: Long? = null)
    private val pending = ArrayList<Fence>()
    private var revoked = false
    private var reserved = 0
    @Synchronized fun reserve(offer: PlayerPcmOriginOffer): Boolean {
        if (revoked || pending.size + reserved >= PlayerPcmLedger.MAX_SEGMENTS || !offer.permit.mayDeliver()) return false
        reserved++
        return true
    }
    @Synchronized fun cancelReservation() { check(reserved > 0); reserved-- }

    @Synchronized fun register(offer: PlayerPcmOriginOffer, transfer: PlayerPcmOriginTransfer,
        receipt: PlayerPcmProcessReceipt, settle: () -> Unit): Boolean {
        if (revoked || reserved <= 0 || !transfer.owned.isCurrent()) return false
        require(transfer.occurrence == offer.occurrence && transfer.sourceRange == transfer.owned.source &&
            transfer.sourceRange.epoch == ledgerEpoch && transfer.sourceRange.start >= offer.sourceRange.start &&
            transfer.sourceRange.endExclusive <= offer.sourceRange.endExclusive &&
            transfer.owned.byteLength.toLong() == Math.multiplyExact(transfer.sourceRange.frames, offer.frameBytes.toLong()) &&
            receipt.afterFrontier.converterInstanceGeneration == receipt.beforeFrontier.converterInstanceGeneration &&
            receipt.after.sourceFrames - receipt.before.sourceFrames == transfer.sourceRange.frames)
        pending.add(Fence(offer, transfer, receipt.afterFrontier.converterInstanceGeneration, receipt.after.sourceFrames, settle))
        reserved--
        return true
    }

    @Synchronized fun mayPump(scope: PlayerPcmOriginDeliveryScope?): Boolean = !revoked && scope != null && pending.all { fence ->
        fence.offer.permit.mayDeliver() && scope.admits(fence.offer.occurrence, ledgerEpoch, fence.offer.occurrence.descriptorRevision)
    }

    /** Freeze each source-prefix watermark once; later pending output does not delay settled prefixes. */
    @Synchronized fun advance(frontier: PlayerPcmTransformFrontier): List<() -> Unit> {
        if (revoked || frontier.poisoned) return emptyList()
        val accepted = frontier.globallyPhysicallyAcceptedThrough
        val notifications = ArrayList<() -> Unit>()
        val iterator = pending.iterator()
        while (iterator.hasNext()) {
            val fence = iterator.next()
            if (fence.converterGeneration != frontier.converterInstanceGeneration) continue
            if (fence.watermark == null && (frontier.sourceFutureDependencyLowerBound >= fence.inputEnd ||
                    frontier.sourceSealed && frontier.tailComplete)) fence.watermark = frontier.generatedThrough
            val watermark = fence.watermark
            if (watermark != null && accepted != null && accepted >= watermark) {
                iterator.remove()
                val result = PlayerPcmOriginRetirement(fence.offer, fence.offer.occurrence, ledgerEpoch, fence.transfer.sourceRange,
                    PlayerPcmOriginDisposition.PHYSICALLY_ACCEPTED, null)
                notifications.add { fence.settle(); fence.offer.permit.retired(result) }
            }
        }
        return notifications
    }

    @Synchronized fun cancel(reason: OriginCancellation): List<() -> Unit> {
        if (revoked) return emptyList()
        revoked = true
        reserved = 0
        val disposition = when (reason) {
            OriginCancellation.SEEK -> PlayerPcmOriginDisposition.SEEK_CANCELLED
            OriginCancellation.RELEASE -> PlayerPcmOriginDisposition.RELEASE_CANCELLED
            OriginCancellation.POLICY -> PlayerPcmOriginDisposition.POLICY_CANCELLED
        }
        val notifications = pending.map { fence ->
            val result = PlayerPcmOriginRetirement(fence.offer, fence.offer.occurrence, ledgerEpoch, fence.transfer.sourceRange, disposition, null)
            val notify: () -> Unit = { fence.settle(); fence.offer.permit.retired(result) }
            notify
        }
        pending.clear()
        return notifications
    }
}
