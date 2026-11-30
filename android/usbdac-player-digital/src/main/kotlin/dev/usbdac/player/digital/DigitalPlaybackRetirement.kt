package dev.usbdac.player.digital

/** Tracks exact stock outputs until their own AudioTrack release proof arrives. */
internal class DigitalPlaybackRetirement {
    private val active = mutableSetOf<Long>()
    private var admissionClosed = false
    private var nextToken = 0L
    @Synchronized fun opened(): Long {
        check(!admissionClosed && nextToken != Long.MAX_VALUE)
        return (++nextToken).also { active.add(it) }
    }
    @Synchronized fun proved(token: Long) { active.remove(token) }
    @Synchronized fun closeAdmission() { admissionClosed = true }
    @Synchronized fun quiescent(providerHasPendingReleases: Boolean): Boolean =
        admissionClosed && active.isEmpty() && !providerHasPendingReleases
}
