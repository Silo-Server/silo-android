package org.siloserver.silo.android.ui.navigation

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Verifies the `gpt-9` prerequisite: removing the legacy `Library` section
 * from Android Phone Settings must never strand `Watchlist`, `Favorites`,
 * `Watch History`, or `Collections`. All four routes stay 1-tap reachable
 * via [PhonePersonalLibraryDestinations] in the Profile Menu.
 */
class PhonePersonalLibraryDestinationsTest {
    @Test
    fun profileMenuExposesAllFourPersonalLibraryRoutes() {
        val routes = PhonePersonalLibraryDestinations.Entry.entries.map { it.route.route }
        assertEquals(
            listOf(
                Route.Watchlist.route,
                Route.Favorites.route,
                Route.History.route,
                Route.Collections().route,
            ),
            routes,
        )
    }

    @Test
    fun eachDestinationDispatchesItsNavigationCallback() {
        val visited = mutableListOf<String>()
        val nav = PersonalLibraryNavigation(
            onWatchlist = { visited += Route.Watchlist.route },
            onFavorites = { visited += Route.Favorites.route },
            onHistory = { visited += Route.History.route },
            onCollections = { visited += Route.Collections().route },
        )

        PhonePersonalLibraryDestinations.Entry.entries.forEach { entry ->
            PhonePersonalLibraryDestinations.dispatch(entry, nav)
        }

        assertEquals(
            listOf(
                Route.Watchlist.route,
                Route.Favorites.route,
                Route.History.route,
                Route.Collections().route,
            ),
            visited,
        )
    }
}
