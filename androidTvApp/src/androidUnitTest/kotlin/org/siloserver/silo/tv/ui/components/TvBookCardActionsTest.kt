package org.siloserver.silo.tv.ui.components

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.model.book.BookCard
import org.siloserver.silo.model.section.ResolvedSection
import org.siloserver.silo.model.section.SectionItem
import org.siloserver.silo.tv.ui.screens.home.tvSectionCardActions
import kotlin.test.assertEquals

/** A book's card plays its audiobook; an audiobook's Continue card is saved as its book. */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TvBookCardActionsTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `the remote's Play starts the audiobook of a focused book`() {
        val played = mutableListOf<Pair<String, String>>()
        val firstCard = FocusRequester()
        val book = SectionItem(
            contentId = "book-1", type = "book", title = "Book", playContentId = "audio-1",
            book = BookCard(formats = listOf("audiobook"), format = "audiobook"),
        )
        compose.setContent {
            CompositionLocalProvider(LocalTvCardPlay provides TvCardPlay { id, type, _, _ -> played += id to type }) {
                TvMediaRow(title = "Row", items = listOf(book), onItemClick = {}, playKeyStartsCards = true, firstItemFocusRequester = firstCard)
            }
        }
        compose.runOnIdle { firstCard.requestFocus() }

        compose.onNode(isFocused()).performKeyInput { pressKey(Key.MediaPlay) }

        compose.runOnIdle { assertEquals(listOf("audio-1" to "audiobook"), played) }
    }

    @Test
    fun `the menu of a Continue card plays and finishes its audiobook and favorites its book`() {
        val card = SectionItem(contentId = "audio-1", type = "audiobook", title = "Book", workId = "book-1", positionSeconds = 60.0)
        val done = mutableListOf<Pair<String, String>>()
        lateinit var menu: TvMediaCardActions
        compose.setContent {
            menu = tvSectionCardActions(
                onPlayItem = { id, _, _, _ -> done += "play" to id },
                onSetWatched = { id, _ -> done += "finished" to id },
                onToggleFavorite = { id, _ -> done += "favorite" to id },
                onToggleWatchlist = { id, _ -> done += "watchlist" to id },
                onRemoveFromHome = {},
            )(ResolvedSection(id = "cl", sectionType = "continue_watching", title = "Continue Listening"), card)
        }

        compose.runOnIdle {
            menu.onPlay?.invoke()
            menu.onSetWatched?.invoke(true)
            menu.onToggleFavorite?.invoke(true)
            menu.onToggleWatchlist?.invoke(true)
            assertEquals(
                listOf("play" to "audio-1", "finished" to "audio-1", "favorite" to "book-1", "watchlist" to "book-1"),
                done,
            )
        }
    }
}
