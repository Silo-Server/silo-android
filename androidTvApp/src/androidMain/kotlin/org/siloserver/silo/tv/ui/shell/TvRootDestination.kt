package org.siloserver.silo.tv.ui.shell

/**
 * Identifies which top-level destination the menu bar selects/highlights:
 * `Home`, one tab per visible [TvLibraryTabType], For You, then `Calendar`.
 * Search and the profile avatar sit outside the tabs, and Requests lives in
 * the profile menu. Mirrors tvOS `TVRootDestination`.
 */
sealed class TvRootDestination {
    /** Curated landing surface. Always the first tab. */
    data object Home : TvRootDestination()

    /** A library content-type tab (Movies / Series / Music / Audiobooks). */
    data class LibraryType(val type: TvLibraryTabType) : TvRootDestination()

    /** Standalone Live TV (IPTV) tab, positioned between library tabs and For You. */
    data object Iptv : TvRootDestination() // IPTV-HOOK: Live TV root destination

    /** Personal recommendations ("For You") — tvOS `.recommendations`. */
    data object ForYou : TvRootDestination()

    /** Upcoming releases by week. */
    data object Calendar : TvRootDestination()
}
