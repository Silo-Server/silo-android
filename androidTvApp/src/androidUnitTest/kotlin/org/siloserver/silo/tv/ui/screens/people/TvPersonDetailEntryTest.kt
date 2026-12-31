package org.siloserver.silo.tv.ui.screens.people

import android.app.Application
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasRequestFocusAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.Dp
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.domain.MediaActionsCoordinator
import org.siloserver.silo.model.catalog.BrowseItem
import org.siloserver.silo.model.catalog.Person
import org.siloserver.silo.network.api.PersonalDataApi
import org.siloserver.silo.repository.PersonalDataRepository

/** A poster can take focus before the filter chips do; the page must still open at its top. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w960dp-h540dp-xhdpi")
class TvPersonDetailEntryTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val state = TvPersonDetailUiState(
        isLoading = false,
        person = Person(id = 1, name = NAME),
        items = (1..12).map { BrowseItem(contentId = "movie$it", title = if (it == 1) FIRST else "Movie $it", type = "movie") },
        totalItems = 12,
    )

    private val client = HttpClient(MockEngine { error("Unexpected request ${it.url}") })

    @Before
    fun setUp() {
        startKoin {
            modules(module { single { MediaActionsCoordinator(PersonalDataRepository(PersonalDataApi(client))) } })
        }
    }

    @After
    fun tearDown() {
        client.close()
        stopKoin()
    }

    @Test
    fun opensAtItsTopWithTheChipFocused() {
        show()
        val top = nameTop()
        settle()

        composeRule.onNode(hasText(TvPersonMediaFilter.All.name) and hasRequestFocusAction()).assertIsFocused()
        assertEquals(top, nameTop())
    }

    @Test
    fun aPosterFocusedLaterStillScrollsIntoView() {
        show()
        val top = nameTop()
        settle()
        poster().performSemanticsAction(SemanticsActions.RequestFocus)
        settle()

        assertTrue("name still at ${nameTop()}", nameTop() < top)
    }

    private fun show() {
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            TvPersonDetailContent(
                person = checkNotNull(state.person),
                state = state,
                onFilterSelected = {},
                onLoadMore = {},
                onRetryItems = {},
                onOpenItemDetail = {},
            )
        }
        composeRule.mainClock.advanceTimeByFrame()
    }

    /** In small steps: one long jump skips the frames in which focus moves on from the poster. */
    private fun settle() = repeat(40) {
        composeRule.mainClock.advanceTimeBy(50)
        composeRule.waitForIdle()
    }

    private fun poster(): SemanticsNodeInteraction = composeRule.onNode(
        (hasText(FIRST, substring = true) or hasContentDescription(FIRST, substring = true)) and hasRequestFocusAction(),
    )

    private fun nameTop(): Dp = composeRule.onNodeWithText(NAME).getUnclippedBoundsInRoot().top

    private companion object {
        const val NAME = "Harper Quill"
        const val FIRST = "First Film"
    }
}
