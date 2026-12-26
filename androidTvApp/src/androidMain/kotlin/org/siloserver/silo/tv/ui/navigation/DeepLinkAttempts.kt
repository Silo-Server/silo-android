package org.siloserver.silo.tv.ui.navigation

/**
 * Counts how often the deep link in the queue was navigated to. A link leaves
 * the queue when it arrives or is given up, so the same link sent again later
 * starts at zero.
 */
internal class DeepLinkAttempts {
    private var link: Any? = null
    private var count = 0

    /** Follows the queue; [queued] is null while it is empty. */
    fun onQueueChanged(queued: Any?) {
        if (queued == link) return
        link = queued
        count = 0
    }

    /** The number of the next attempt, or null once the queued link used them all up. */
    fun next(): Int? {
        if (count >= MAX_DEEP_LINK_NAV_ATTEMPTS) return null
        count++
        return count
    }
}

/**
 * Upper bound on re-navigations for one queued deep link. Arrival-gated
 * consumption (see the collector in [TvAppNavigation]) retries a dropped
 * navigation whenever the back stack settles; a link whose target can never
 * become current must not retry forever.
 */
private const val MAX_DEEP_LINK_NAV_ATTEMPTS = 3
