package org.siloserver.silo.common.player

/**
 * The furthest position the mounted item may be sought to while a Live TV
 * channel plays: the channel's own position, in the player's timeline.
 *
 * The player screens clamp their own seeks in source time. This is for the
 * paths that never pass through a screen: a media session seek from the lock
 * screen, a notification, a headset, Bluetooth or the Assistant, and the
 * picture-in-picture skip action. With no claim (library playback) nothing
 * is limited.
 */
object LiveSeekLimit {
    private class Claim(val owner: Any, val limitMs: () -> Long?)

    @Volatile
    private var claim: Claim? = null

    /** True while a channel's player holds the limit. */
    val isActive: Boolean get() = claim != null

    /** [limitMs] answers the channel's position on the mounted timeline, or null while unknown. */
    fun claim(owner: Any, limitMs: () -> Long?) {
        claim = Claim(owner, limitMs)
    }

    /** Releases [owner]'s claim; a newer player's claim is left alone. */
    fun release(owner: Any) {
        if (claim?.owner === owner) claim = null
    }

    /**
     * [targetMs] kept at or before the channel's position. While that
     * position is unknown nothing moves forward of [currentMs].
     */
    fun clamp(targetMs: Long, currentMs: Long): Long {
        val held = claim ?: return targetMs
        val limit = held.limitMs()?.coerceAtLeast(0L) ?: currentMs.coerceAtLeast(0L)
        return targetMs.coerceAtMost(limit)
    }
}
