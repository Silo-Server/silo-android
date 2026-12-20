package org.siloserver.silo.tv.ui.screens.detail

import android.app.Application
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.common.episodegaps.SeasonPickerModel
import org.siloserver.silo.common.episodegaps.rememberSeasonPicker
import org.siloserver.silo.model.catalog.Season
import org.siloserver.silo.model.catalog.SeasonPickerEntry
import org.siloserver.silo.model.catalog.UnavailableSeason
import kotlin.test.assertEquals

/** A rail marker selected from outside the season row moves focus to the entry it stands for. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TvSeriesModePickerFocusTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun aMarkerSelectedOnTheRailFocusesItsUnfoldedRunsFoldNotTheSelectedSeason() {
        val library = listOf(Season(contentId = "season-1", seasonNumber = 1), Season(contentId = "season-5", seasonNumber = 5))
        val missing = (2..4).map { UnavailableSeason(contentId = "season-$it", seasonNumber = it, state = "missing") }
        val outside = FocusRequester()
        var request by mutableStateOf<TvSeasonPickerFocus?>(null)
        var picker: SeasonPickerModel? = null
        composeRule.setContent {
            picker = rememberSeasonPicker(library, missing, resetKey = "series")
            Column {
                // Stands in for the episode rail below the row.
                Box(Modifier.size(10.dp).focusRequester(outside).focusable())
                TvSeriesModePicker(seasons = library, selectedSeason = 1, onSeasonSelected = {}, picker = picker, focusRequest = request)
            }
        }
        composeRule.runOnIdle { outside.requestFocus() }
        composeRule.runOnIdle {
            val run = picker!!.entries.filterIsInstance<SeasonPickerEntry.Run>().single().run
            picker!!.toggleRun(run)
            request = TvSeasonPickerFocus(run.key, 1)
        }
        composeRule.waitForIdle()

        val focused = composeRule.onNode(isFocused()).fetchSemanticsNode()
        val label = focused.config.getOrElse(SemanticsProperties.ContentDescription) { emptyList() }.joinToString()
        assertEquals("Fold seasons 2 to 4", label)
    }
}
