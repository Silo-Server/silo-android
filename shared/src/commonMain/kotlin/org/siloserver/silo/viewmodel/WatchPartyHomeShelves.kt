package org.siloserver.silo.viewmodel

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import org.siloserver.silo.model.catalog.BrowseItem
import org.siloserver.silo.model.section.ResolvedSection
import org.siloserver.silo.model.section.SectionItem
import org.siloserver.silo.network.getOrNull
import org.siloserver.silo.repository.CatalogRepository
import org.siloserver.silo.repository.SectionRepository

/** The party picker's own rows, shown under the group's: read once each time it opens. */
data class WatchPartyHomeShelves(
    val loading: Boolean = true,
    /** This profile's Continue Watching. */
    val resume: List<SectionItem> = emptyList(),
    /** Home's discovery rows, with only the titles a party can play. */
    val discovery: List<ResolvedSection> = emptyList(),
    val recentMovies: List<BrowseItem> = emptyList(),
    val recentSeries: List<BrowseItem> = emptyList(),
)

/**
 * Home rows the picker skips, as on the web: personal rows are
 * covered by the group rows or would leak one member's history, and
 * per-library recently-added rows are replaced by the picker's own.
 */
private val skippedHomeSectionTypes = setOf(
    "recently_added", "recently_released", "new_to_library", "continue_watching", "in_progress", "next_up",
    "next_in_series", "watchlist", "favorites", "requested_by_you", "profile_activity_feed", "because_you_watched",
    "recommended_for_you", "similar_users_liked", "taste_match", "forgotten_favorites",
)
private const val MAX_DISCOVERY_ROWS = 4
private const val RECENT_TITLES = 24

/** Reads the picker's own rows. A read that fails leaves out only its rows. */
suspend fun WatchPartyPickerViewModel.loadHomeShelves(
    membership: Long,
    sections: SectionRepository,
    catalog: CatalogRepository,
): WatchPartyHomeShelves = loadHome(
    membership, sections.captureHomeAuthority(), sections::isHomeAuthorityCurrent, WatchPartyHomeShelves(loading = false),
) { owner ->
    suspend fun recent(type: String): List<BrowseItem> =
        catalog.browse(mediaType = type, sort = "added_at", order = "desc", limit = RECENT_TITLES)
            .getOrNull()?.items.orEmpty().filter { it.type == type }
    coroutineScope {
        val home = async { sections.getWatchPartyHomeSections(owner).getOrNull()?.sections.orEmpty() }
        val movies = async { recent("movie") }
        val series = async { recent("series") }
        val homeSections = home.await()
        WatchPartyHomeShelves(
            loading = false,
            resume = homeSections
                .firstOrNull { it.sectionType == "continue_watching" || it.sectionType == "in_progress" }
                ?.items.orEmpty().filter { it.type == "movie" || it.type == "episode" },
            discovery = homeSections
                .filter { it.sectionType.lowercase() !in skippedHomeSectionTypes }
                .map { section -> section.copy(items = section.items.filter { it.type == "movie" || it.type == "series" }) }
                .filter { it.items.isNotEmpty() }
                .take(MAX_DISCOVERY_ROWS),
            recentMovies = movies.await(),
            recentSeries = series.await(),
        )
    }
}
