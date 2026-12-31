package org.siloserver.silo.tv.ui.screens.calendar

import android.app.Application
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.model.calendar.CalendarItem

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w960dp-h540dp-land")
class TvCalendarFocusTest {
    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var focusManager: FocusManager
    private var focusedCard: String? = null

    private fun day(date: String, cards: Int) = (1..cards).map {
        CalendarItem(contentId = "$date/$it", type = "movie", title = "Film $it", airDate = date, localAirDate = date)
    }

    private fun move(direction: FocusDirection) {
        composeRule.runOnIdle { focusManager.moveFocus(direction) }
        composeRule.waitForIdle()
    }

    @Test
    fun aDayRowKeepsItsCardWhileFocusVisitsAnotherRow() {
        // A longer row under a shorter one, entered at its last card.
        var longRowRequest by mutableIntStateOf(1)
        composeRule.setContent {
            focusManager = LocalFocusManager.current
            Column {
                listOf(Triple("2026-10-26", 2, 0), Triple("2026-10-27", 5, longRowRequest)).forEach { (date, cards, request) ->
                    DayShelf(
                        date = date,
                        isToday = false,
                        items = day(date, cards),
                        focusRequest = request,
                        focusItemIndex = if (request > 0) 4 else 0,
                        isRestoringCard = { false },
                        onFocusApplied = { longRowRequest = 0 },
                        onItemFocusChanged = { item, _, focused -> if (focused) focusedCard = item.contentId },
                        onOpenItemDetailSelection = { _, _, _ -> },
                    )
                }
            }
        }
        composeRule.waitForIdle()
        assertEquals("2026-10-27/5", focusedCard)

        move(FocusDirection.Up)
        assertEquals("a row not visited yet starts at its first card", "2026-10-26/1", focusedCard)
        move(FocusDirection.Down)
        assertEquals("2026-10-27/5", focusedCard)
        move(FocusDirection.Left)
        assertEquals("2026-10-27/4", focusedCard)
        move(FocusDirection.Up)
        move(FocusDirection.Down)
        assertEquals("2026-10-27/4", focusedCard)
    }

    @Test
    fun enteringTheWeekStripLandsOnTheSelectedDay() {
        val above = FocusRequester()
        val selectedDay = FocusRequester()
        composeRule.setContent {
            focusManager = LocalFocusManager.current
            Column {
                Box(Modifier.size(80.dp, 40.dp).focusRequester(above).focusable())
                WeekStrip(
                    weekDates = (26..31).map { "2026-10-$it" } + "2026-11-01",
                    today = "2026-10-31",
                    selectedDay = "2026-10-31",
                    isCurrentWeek = true,
                    hasEvents = { true },
                    selectedDayFocusRequester = selectedDay,
                    onControlFocused = {},
                    onSelectDay = {},
                    onPrevWeek = {},
                    onNextWeek = {},
                    onToday = {},
                )
            }
        }
        composeRule.runOnIdle { above.requestFocus() }
        move(FocusDirection.Down)
        composeRule.onNode(isFocused()).assertTextContains("31")
    }
}
