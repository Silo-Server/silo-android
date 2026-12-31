package org.siloserver.silo.tv.ui.screens.people

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasRequestFocusAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.Dp
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import org.junit.After
import org.junit.Assert.assertEquals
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

/** The grid must not take entry focus for a poster: the page opens on its filter chips, at its top. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w960dp-h540dp-xhdpi")
class TvPersonDetailEntryTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val state = TvPersonDetailUiState(
        isLoading = false,
        person = Person(id = 1, name = NAME),
        items = (1..12).map { BrowseItem(contentId = "movie$it", title = "Movie $it", type = "movie") },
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
        var onScreen by mutableStateOf(true)
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            val saved = rememberSaveableStateHolder()
            if (onScreen) {
                saved.SaveableStateProvider("person") {
                    TvPersonDetailContent(
                        person = checkNotNull(state.person),
                        state = state,
                        onFilterSelected = {},
                        onLoadMore = {},
                        onRetryItems = {},
                        onOpenItemDetail = {},
                    )
                }
            }
        }
        composeRule.mainClock.advanceTimeByFrame()
        val top = nameTop()
        settle()
        assertOnChipAt(top)

        // A poster focused on the way would now count as the one to return to.
        onScreen = false
        settle()
        onScreen = true
        settle()
        assertOnChipAt(top)
    }

    private fun assertOnChipAt(top: Dp) {
        composeRule.onNode(hasText(TvPersonMediaFilter.All.name) and hasRequestFocusAction()).assertIsFocused()
        assertEquals(top, nameTop())
    }

    /** In small steps: one long jump skips the frames in which focus moves. */
    private fun settle() = repeat(40) {
        composeRule.mainClock.advanceTimeBy(50)
        composeRule.waitForIdle()
    }

    private fun nameTop(): Dp = composeRule.onNodeWithText(NAME).getUnclippedBoundsInRoot().top

    private companion object {
        const val NAME = "Harper Quill"
    }
}
