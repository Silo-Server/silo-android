package org.siloserver.silo.tv.ui.shell

/**
 * Inserts [TvRootDestination.Iptv] between the library tabs and `ForYou`,
 * matching `silo-apple`'s top bar order (`Home · Movies · Series · Live TV · For You · Calendar`)
 * without altering upstream [visibleTvRoots] unit-test expectations.
 */
internal fun List<TvRootDestination>.withIptvTab(): List<TvRootDestination> {
    if (any { it == TvRootDestination.Iptv }) return this
    val forYouIdx = indexOfFirst { it == TvRootDestination.ForYou }
    return if (forYouIdx >= 0) {
        toMutableList().apply { add(forYouIdx, TvRootDestination.Iptv) }
    } else {
        this + TvRootDestination.Iptv
    }
}
