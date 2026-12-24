package org.siloserver.silo.android.ui.screens.downloads

import android.app.Application
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.performClick
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.model.download.DownloadMediaType
import kotlin.test.assertTrue

/**
 * The delete question can name downloads that are still running. One that
 * finishes while the question is up is now a saved file nobody was asked
 * about, so confirming must keep it: offline it can't be fetched again.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w411dp-h2400dp")
class DownloadsDeleteQuestionTest {
    @get:Rule
    val compose = createComposeRule()

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var fixture: DownloadsPageFixture

    @Before
    fun openDatabase() {
        fixture = DownloadsPageFixture(tmp)
    }

    @After
    fun closeDatabase() = fixture.close()

    @Test
    fun deletingASeasonKeepsTheEpisodeThatFinishedMeanwhile() {
        val running = episode(1, season = 1)
        val saved = episode(2, season = 1)
        fixture.save(running)
        fixture.finish(saved)
        fixture.finish(episode(3, season = 2))
        val page = fixture.viewModel()
        compose.setContent { DownloadsScreen(onItemClick = {}, viewModel = page) }

        click(hasText("Show"))
        click(hasContentDescription("Remove all under Season 1"))
        waitFor(hasText("Delete 2 Downloads"))
        fixture.finish(running)
        waitUntil { page.uiState.value.sections.flatMap { it.entries }.flatMap { it.items() }.all { it.isComplete } }
        click(hasText("Delete 2 Downloads"))

        // Deletes run in list order, and the running download is first: once the
        // saved one is gone, the running one has had its turn.
        waitUntil { !fixture.isSaved(saved) }
        assertTrue(fixture.isSaved(running), "the download that finished meanwhile was deleted")
    }

    /** Runs the page's own work between checks; waiting alone would leave it standing still. */
    private fun waitUntil(condition: () -> Boolean) = compose.waitUntil(WAIT_MS) {
        compose.waitForIdle()
        condition()
    }

    private fun waitFor(node: SemanticsMatcher) = waitUntil { compose.onAllNodes(node).fetchSemanticsNodes().isNotEmpty() }

    private fun click(node: SemanticsMatcher) {
        waitFor(node)
        compose.onAllNodes(node)[0].performClick()
    }

    private fun episode(id: Int, season: Int) = DownloadsPageFixture.running(id, DownloadMediaType.TvShow, "Show")
        .copy(seriesTitle = "Show", seriesContentId = "show", seasonNumber = season, episodeNumber = id)

    private companion object {
        const val WAIT_MS = 10_000L
    }
}
