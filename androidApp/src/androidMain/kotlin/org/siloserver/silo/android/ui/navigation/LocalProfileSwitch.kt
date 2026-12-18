package org.siloserver.silo.android.ui.navigation

import androidx.compose.runtime.staticCompositionLocalOf

/**
 * Starts "Switch Profile" in the navigation host's scope, which outlives the
 * tab screen the request came from. Run from a tab's own scope, opening a
 * title while settings were still being pushed cancelled the switch.
 */
val LocalProfileSwitch = staticCompositionLocalOf<() -> Unit> { {} }

/**
 * Starts the profile menu's "Add Profile" in the navigation host's scope:
 * the primary profile's PIN first when it has one, then the new-profile
 * form over the screen the menu was opened from.
 */
val LocalAddProfile = staticCompositionLocalOf<() -> Unit> { {} }

/**
 * Direct navigation shortcuts for the profile's personal library lists
 * (`Watchlist`, `Favorites`, `Watch History`, `Collections`), exposed in the
 * phone/tablet Profile Menu so removing the `Library` section from Settings
 * leaves every personal list 1-tap reachable.
 */
data class PersonalLibraryNavigation(
    val onWatchlist: () -> Unit = {},
    val onFavorites: () -> Unit = {},
    val onHistory: () -> Unit = {},
    val onCollections: () -> Unit = {},
)

val LocalPersonalLibraryNavigation = staticCompositionLocalOf { PersonalLibraryNavigation() }

/**
 * Canonical phone/tablet Profile Menu personal library destinations.
 * Verified by unit tests to ensure every route stays reachable from the menu.
 */
object PhonePersonalLibraryDestinations {
    enum class Entry(val route: Route) {
        Watchlist(Route.Watchlist),
        Favorites(Route.Favorites),
        History(Route.History),
        Collections(Route.Collections()),
    }

    fun dispatch(entry: Entry, navigation: PersonalLibraryNavigation) {
        when (entry) {
            Entry.Watchlist -> navigation.onWatchlist()
            Entry.Favorites -> navigation.onFavorites()
            Entry.History -> navigation.onHistory()
            Entry.Collections -> navigation.onCollections()
        }
    }
}
