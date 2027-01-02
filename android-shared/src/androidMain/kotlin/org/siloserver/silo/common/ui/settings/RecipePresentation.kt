package org.siloserver.silo.common.ui.settings

import androidx.annotation.StringRes
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.LibraryBooks
import androidx.compose.material.icons.automirrored.filled.ShowChart
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Autorenew
import androidx.compose.material.icons.filled.BarChart
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.CalendarToday
import androidx.compose.material.icons.filled.CardGiftcard
import androidx.compose.material.icons.filled.Casino
import androidx.compose.material.icons.filled.Diamond
import androidx.compose.material.icons.filled.Eco
import androidx.compose.material.icons.filled.EmojiEvents
import androidx.compose.material.icons.filled.Event
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.HighQuality
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.LiveTv
import androidx.compose.material.icons.filled.People
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.Recommend
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.filled.Stars
import androidx.compose.material.icons.filled.TheaterComedy
import androidx.compose.material.icons.filled.Theaters
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material.icons.filled.ViewCarousel
import androidx.compose.material.icons.filled.Whatshot
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import org.siloserver.silo.common.R
import org.siloserver.silo.common.i18n.serverText
import org.siloserver.silo.model.section.RecipeDefinition
import org.siloserver.silo.model.section.RecipePreset

/** The groups Add Row sorts the server's recipes into, in the order it shows them. */
enum class RecipeGroup(@get:StringRes val title: Int) {
    KeepWatching(R.string.home_addRow_groupKeepWatching),
    WhatsNew(R.string.home_addRow_groupWhatsNew),
    Popular(R.string.home_addRow_groupPopular),
    ForYou(R.string.home_addRow_groupForYou),
    Moods(R.string.home_addRow_groupMoodsDiscovery),
    More(R.string.home_addRow_groupMore),
}

private class RecipeLook(val group: RecipeGroup, @StringRes val title: Int, @StringRes val subtitle: Int, val icon: ImageVector)

/** In display order. A recipe this build doesn't know goes under More, in the server's words. */
private val looks = linkedMapOf(
    "continue_watching" to RecipeLook(RecipeGroup.KeepWatching, R.string.home_section_continueWatching, R.string.home_addRow_subContinueWatching, Icons.Default.PlayCircle),
    "next_in_series" to RecipeLook(RecipeGroup.KeepWatching, R.string.home_recipe_nextInSeriesDefault_name, R.string.home_addRow_subNextInSeries, Icons.AutoMirrored.Default.LibraryBooks),
    "watchlist" to RecipeLook(RecipeGroup.KeepWatching, R.string.detail_watchlist, R.string.home_addRow_subWatchlist, Icons.Default.Bookmark),
    "favorites" to RecipeLook(RecipeGroup.KeepWatching, R.string.home_recipe_favoritesDefault_name, R.string.home_addRow_subFavorites, Icons.Default.Favorite),
    "recently_added" to RecipeLook(RecipeGroup.WhatsNew, R.string.home_section_recentlyAdded, R.string.home_addRow_subRecentlyAdded, Icons.Default.AutoAwesome),
    "recently_released" to RecipeLook(RecipeGroup.WhatsNew, R.string.home_recipe_recentlyReleasedDefault_name, R.string.home_addRow_subNewReleases, Icons.Default.CalendarToday),
    "new_to_library" to RecipeLook(RecipeGroup.WhatsNew, R.string.home_addRow_recipeNewThisMonth, R.string.home_addRow_subNewThisMonth, Icons.Default.Event),
    "returning_shows" to RecipeLook(RecipeGroup.WhatsNew, R.string.home_section_returningShows, R.string.home_addRow_subReturningShows, Icons.Default.Autorenew),
    "trending_on_server" to RecipeLook(RecipeGroup.Popular, R.string.home_section_trendingOnServer, R.string.home_addRow_subTrendingOnServer, Icons.AutoMirrored.Default.ShowChart),
    "most_watched" to RecipeLook(RecipeGroup.Popular, R.string.home_addRow_recipeMostWatched, R.string.home_addRow_subMostWatched, Icons.Default.BarChart),
    "trending_discover" to RecipeLook(RecipeGroup.Popular, R.string.home_addRow_recipeTrendingWorldwide, R.string.home_addRow_subTrendingWorldwide, Icons.Default.Whatshot),
    "profile_activity_feed" to RecipeLook(RecipeGroup.Popular, R.string.home_recipe_paHousehold_name, R.string.home_addRow_subWhatOthersWatched, Icons.Default.People),
    "recommended_for_you" to RecipeLook(RecipeGroup.ForYou, R.string.home_section_recommendedForYou, R.string.home_addRow_subRecommendedForYou, Icons.Default.Recommend),
    "because_you_watched" to RecipeLook(RecipeGroup.ForYou, R.string.home_section_becauseYouWatched, R.string.home_addRow_subBecauseYouWatched, Icons.Default.LiveTv),
    "similar_users_liked" to RecipeLook(RecipeGroup.ForYou, R.string.home_section_profilesLikeYouEnjoyed, R.string.home_addRow_subProfilesLikeYou, Icons.Default.Groups),
    "taste_match" to RecipeLook(RecipeGroup.ForYou, R.string.home_section_topPicksToday, R.string.home_addRow_subTopPicksToday, Icons.Default.Stars),
    "mood_collection" to RecipeLook(RecipeGroup.Moods, R.string.home_addRow_recipeMoodPicks, R.string.home_addRow_subMoodPicks, Icons.Default.TheaterComedy),
    "seasonal_themed" to RecipeLook(RecipeGroup.Moods, R.string.home_section_seasonalPicks, R.string.home_addRow_subSeasonalPicks, Icons.Default.Eco),
    "editorial_spotlight" to RecipeLook(RecipeGroup.Moods, R.string.home_addRow_recipeSpotlight, R.string.home_addRow_subSpotlight, Icons.Default.Theaters),
    "format_showcase" to RecipeLook(RecipeGroup.Moods, R.string.home_addRow_recipeFormatShowcase, R.string.home_addRow_subFormatShowcase, Icons.Default.HighQuality),
    "hidden_gems" to RecipeLook(RecipeGroup.Moods, R.string.home_section_hiddenGems, R.string.home_addRow_subHiddenGems, Icons.Default.Diamond),
    "critically_acclaimed" to RecipeLook(RecipeGroup.Moods, R.string.home_recipe_caImdb_name, R.string.home_addRow_subCriticallyAcclaimed, Icons.Default.EmojiEvents),
    "forgotten_favorites" to RecipeLook(RecipeGroup.Moods, R.string.home_recipe_ffDefault_name, R.string.home_addRow_subForgottenFavorites, Icons.Default.History),
    "genre_roulette" to RecipeLook(RecipeGroup.Moods, R.string.home_recipe_genreRouletteWeekly_name, R.string.home_addRow_subGenreRoulette, Icons.Default.Casino),
    "random" to RecipeLook(RecipeGroup.Moods, R.string.home_recipe_randomDefault_name, R.string.home_addRow_subSurpriseMe, Icons.Default.Shuffle),
    "short_watches" to RecipeLook(RecipeGroup.Moods, R.string.home_recipe_shortWatchesDefault_name, R.string.home_addRow_subShortAndSweet, Icons.Default.Timer),
    "anniversaries" to RecipeLook(RecipeGroup.Moods, R.string.home_recipe_anniversariesDefault_name, R.string.home_addRow_subAnniversaries, Icons.Default.CardGiftcard),
)

/** One recipe as Add Row lists it. */
data class RecipeEntry(val recipe: RecipeDefinition, val group: RecipeGroup, val title: String, val subtitle: String, val icon: ImageVector)

@Composable
fun recipeEntries(recipes: List<RecipeDefinition>): List<RecipeEntry> {
    val ranked = looks.keys.withIndex().associate { it.value to it.index }
    return recipes.sortedBy { ranked[it.type] ?: Int.MAX_VALUE }.map { recipe ->
        val look = looks[recipe.type]
        val first = recipe.presets.first()
        RecipeEntry(
            recipe = recipe,
            group = look?.group ?: RecipeGroup.More,
            title = look?.let { stringResource(it.title) } ?: first.name(),
            subtitle = look?.let { stringResource(it.subtitle) } ?: first.summary(),
            icon = look?.icon ?: Icons.Default.ViewCarousel,
        )
    }
}

@Composable
fun RecipePreset.name(): String = serverText(displayName, displayNameKey)

@Composable
fun RecipePreset.summary(): String = serverText(descriptionShort, descriptionShortKey)

/** The longer description where the preset has one. */
@Composable
fun RecipePreset.details(): String =
    if (descriptionLong.isBlank()) summary() else serverText(descriptionLong, descriptionLongKey)
