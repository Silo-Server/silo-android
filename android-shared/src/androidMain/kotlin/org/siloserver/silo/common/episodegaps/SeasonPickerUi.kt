package org.siloserver.silo.common.episodegaps

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CalendarMonth
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.UnfoldLess
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.siloserver.silo.common.R
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.i18n.isRightToLeftText
import org.siloserver.silo.common.i18n.isolated
import org.siloserver.silo.common.i18n.stringResourceWithNames
import androidx.compose.ui.res.pluralStringResource
import org.siloserver.silo.model.catalog.MissingSeasonRun
import org.siloserver.silo.model.catalog.Season
import org.siloserver.silo.model.catalog.SeasonPicker
import org.siloserver.silo.model.catalog.SeasonPickerEntry
import org.siloserver.silo.model.catalog.UnavailableSeason

/*
 * Drawing and text shared by the phone and TV season pickers for the seasons
 * a library has none of: a missing season (amber, alert icon), an upcoming
 * one (dashed, calendar icon), a folded run of missing seasons, and the Fold
 * entry at each end of an unfolded run.
 */

/**
 * A series page's season picker entries, and the toggle that unfolds or
 * folds a run of missing seasons.
 */
class SeasonPickerModel(
    val entries: List<SeasonPickerEntry>,
    private val library: List<Season>,
    private val unavailable: List<UnavailableSeason>,
    /** Unfolds a folded run, or folds an unfolded one. */
    val toggleRun: (MissingSeasonRun) -> Unit,
) {
    /** How many seasons the library has none of are listed; unfolding a run leaves it unchanged. */
    val unavailableCount: Int get() = unavailable.size

    /**
     * The season numbered [seasonNumber] as the page's season reads take it,
     * when it is one the library has none of; null for a library season.
     */
    fun season(seasonNumber: Int?): Season? = SeasonPicker.unavailableSeason(library, unavailable, seasonNumber)?.toSeason()
}

/**
 * The picker of the library's [seasons] with the [unavailable] ones. Runs
 * fold back when [resetKey] (the title) changes.
 */
@Composable
fun rememberSeasonPicker(seasons: List<Season>, unavailable: List<UnavailableSeason>, resetKey: Any?): SeasonPickerModel {
    var unfolded by remember(resetKey) { mutableStateOf(emptySet<String>()) }
    val entries = remember(seasons, unavailable, unfolded) { SeasonPicker.entries(seasons, unavailable, unfolded) }
    // The same model while nothing changed, so the pickers can skip recomposing.
    // Keyed on resetKey too, so toggleRun never writes a discarded unfold state.
    return remember(entries, seasons, unavailable, resetKey) {
        SeasonPickerModel(entries, seasons, unavailable) { run ->
            unfolded = if (run.key in unfolded) unfolded - run.key else unfolded + run.key
        }
    }
}

/** Whether [this] entry stands for season [seasonNumber]: the season itself, or a folded run holding it. */
fun SeasonPickerEntry.holds(seasonNumber: Int?): Boolean = when (this) {
    is SeasonPickerEntry.Library -> season.seasonNumber == seasonNumber
    is SeasonPickerEntry.Unavailable -> season.seasonNumber == seasonNumber
    is SeasonPickerEntry.Run -> run.seasons.any { it.seasonNumber == seasonNumber }
    is SeasonPickerEntry.Fold -> false
}

/** The season an entry selects: a library season, or one the library has none of; null for a run or Fold. */
val SeasonPickerEntry.selectableSeason: Season?
    get() = when (this) {
        is SeasonPickerEntry.Library -> season
        is SeasonPickerEntry.Unavailable -> season.toSeason()
        else -> null
    }

/** The run a folded run or Fold entry unfolds or folds back; null for a season. */
val SeasonPickerEntry.foldRun: MissingSeasonRun?
    get() = when (this) {
        is SeasonPickerEntry.Run -> run
        is SeasonPickerEntry.Fold -> run
        else -> null
    }

/** The icon an entry for a season the library has none of leads with; null for a library season. */
val SeasonPickerEntry.icon: ImageVector?
    get() = when (this) {
        is SeasonPickerEntry.Library -> null
        is SeasonPickerEntry.Unavailable -> if (season.isUpcoming) Icons.Outlined.CalendarMonth else Icons.Outlined.ErrorOutline
        is SeasonPickerEntry.Run -> Icons.Outlined.ErrorOutline
        is SeasonPickerEntry.Fold -> Icons.Outlined.UnfoldLess
    }

/** The icon's colour: amber for missing seasons and Fold, the outline's white for upcoming ones. */
val SeasonPickerEntry.accent: Color
    get() = if (this is SeasonPickerEntry.Unavailable && season.isUpcoming) Color.White.copy(alpha = 0.8f) else GapAmber

/**
 * The icon's tint, matching [seasonPickerOutline]: [accent] on the dark
 * picker, and on a selected or focused entry's white fill ([onLight]) darker
 * amber for missing seasons, runs and Fold, black for upcoming ones.
 */
fun SeasonPickerEntry.iconTint(onLight: Boolean): Color = when {
    !onLight -> accent
    this is SeasonPickerEntry.Unavailable && season.isUpcoming -> Color.Black
    else -> GapAmberOnLight
}

/** "Seasons 2–16" for a folded run, "Fold" at either end of an unfolded one; null for a season's own entry. */
@Composable
fun seasonRunText(entry: SeasonPickerEntry): String? = when (entry) {
    is SeasonPickerEntry.Run -> stringResource(R.string.detail_seasons_missingRun, LocaleFormat.integer(entry.run.first.seasonNumber), LocaleFormat.integer(entry.run.last.seasonNumber))
    is SeasonPickerEntry.Fold -> stringResource(R.string.detail_missing_fold)
    else -> null
}

/** The premiere date of an upcoming season in the viewer's locale ("Jan 7, 2027"). */
@Composable
private fun seasonPremiereDate(season: UnavailableSeason): String = gapDateText(season.firstAirDate)

/** The premiere date an upcoming season's entry shows beside its name; null for any other entry. */
@Composable
fun seasonPickerDate(entry: SeasonPickerEntry): String? {
    val season = (entry as? SeasonPickerEntry.Unavailable)?.season?.takeIf { it.isUpcoming } ?: return null
    if (season.firstAirDate.isNullOrBlank()) return null
    return seasonPremiereDate(season)
}

/**
 * What a screen reader says for an entry of a season the library has none
 * of; null for a library season, which keeps its own label. [name] is the
 * season's name as the picker shows it ("Season 5").
 */
@Composable
fun seasonPickerAccessibilityLabel(entry: SeasonPickerEntry, name: String): String? = when (entry) {
    is SeasonPickerEntry.Library -> null
    is SeasonPickerEntry.Unavailable -> if (entry.season.isUpcoming) {
        stringResourceWithNames(R.string.detail_seasons_upcomingLabel, name, seasonPremiereDate(entry.season))
    } else {
        // The season's name is isolated, as in stringResourceWithNames; the
        // count-first plural helper doesn't fit this label's placeholders.
        val count = entry.season.airedEpisodeCount
        pluralStringResource(R.plurals.detail_seasons_missingLabel, count, isolated(arrayOf(name), isRightToLeftText())[0], count)
    }
    is SeasonPickerEntry.Run -> {
        val count = entry.run.seasons.size
        pluralStringResource(R.plurals.detail_seasons_missingRunLabel, count, LocaleFormat.integer(entry.run.first.seasonNumber), LocaleFormat.integer(entry.run.last.seasonNumber), count)
    }
    is SeasonPickerEntry.Fold -> stringResource(R.string.detail_seasons_foldRunLabel, LocaleFormat.integer(entry.run.first.seasonNumber), LocaleFormat.integer(entry.run.last.seasonNumber))
}

/**
 * The outline of an entry for a season the library has none of: solid amber
 * for a missing season or run, dashed white for an upcoming one, dashed amber
 * for Fold. Drawn inside the bounds; a library season's entry gets none.
 * It stays on a selected or focused entry, as the web keeps a season card's
 * outline on hover and focus: [onLight] draws it in darker colours that
 * read on that entry's white fill.
 */
fun Modifier.seasonPickerOutline(entry: SeasonPickerEntry, cornerRadius: (Size) -> Float, onLight: Boolean = false): Modifier {
    if (entry is SeasonPickerEntry.Library) return this
    val upcoming = entry is SeasonPickerEntry.Unavailable && entry.season.isUpcoming
    val dashed = upcoming || entry is SeasonPickerEntry.Fold
    val color = when {
        onLight && upcoming -> Color.Black.copy(alpha = 0.45f)
        onLight -> GapAmberOnLight
        upcoming -> Color.White.copy(alpha = 0.45f)
        else -> GapAmber.copy(alpha = 0.7f)
    }
    return drawWithContent {
        drawContent()
        val width = 1.5.dp.toPx()
        val inset = width / 2
        val radius = cornerRadius(size) - inset
        drawRoundRect(
            color = color,
            topLeft = Offset(inset, inset),
            size = Size(size.width - width, size.height - width),
            cornerRadius = CornerRadius(radius, radius),
            style = Stroke(width, pathEffect = if (dashed) PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 4.dp.toPx())) else null),
        )
    }
}
