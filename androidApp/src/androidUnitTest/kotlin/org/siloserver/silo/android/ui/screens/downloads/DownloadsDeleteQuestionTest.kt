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
import org.siloserver.silo.model.download.DownloadSidecar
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
    fun aSeasonKeepsTheEpisodeThatFinishedMeanwhile() = keepsWhatFinishedMeanwhile(
        running = episode(1, season = 1),
        saved = listOf(episode(2, season = 1), episode(3, season = 2)),
    ) {
        click(hasText("Show"))
        click(hasContentDescription("Remove all under Season 1"))
    }

    @Test
    fun aSectionKeepsTheEpisodeThatFinishedMeanwhile() = keepsWhatFinishedMeanwhile(
        running = episode(1, season = 1),
        saved = listOf(episode(2, season = 1)),
    ) {
        click(hasContentDescription("Delete all in", substring = true))
    }

    @Test
    fun aSelectionKeepsTheMovieThatFinishedMeanwhile() = keepsWhatFinishedMeanwhile(
        // Movies are listed newest first, so the running one is deleted first.
        running = movie(1, updatedAtMs = 2),
        saved = listOf(movie(2, updatedAtMs = 1)),
    ) {
        selectAll()
        click(hasText("Delete 2 ·", substring = true))
    }

    @Test
    fun oneSelectedMovieIsKeptWhenItFinishedMeanwhile() = keepsWhatFinishedMeanwhile(
        running = movie(1, updatedAtMs = 1),
        saved = emptyList(),
        // The words depend on what the page knows about the download; either button confirms.
        confirm = hasText("Discard Download") or hasText("Delete Download"),
    ) {
        selectAll()
        click(hasText("Delete 1 ·", substring = true))
    }

    private fun keepsWhatFinishedMeanwhile(
        running: DownloadSidecar,
        saved: List<DownloadSidecar>,
        confirm: SemanticsMatcher = hasText("Delete 2 Downloads"),
        ask: () -> Unit,
    ) {
        fixture.save(running)
        saved.forEach(fixture::finish)
        val page = fixture.viewModel()
        compose.setContent { DownloadsScreen(onItemClick = {}, viewModel = page) }

        ask()
        waitFor(confirm)
        fixture.finish(running)
        waitUntil {
            page.uiState.value.sections.flatMap { it.entries }.flatMap { it.items() }.all { it.isComplete }
        }
        click(confirm)

        if (saved.isEmpty()) {
            // Nothing should happen, so there is no end to wait for: leave a wrong delete time to run.
            runCatching { waitUntil(NOTHING_HAPPENS_MS) { !fixture.isSaved(running) } }
        } else {
            // Deletes run in list order, and the running download is first: once the
            // saved one is gone, the running one has had its turn.
            waitUntil { !fixture.isSaved(saved.first()) }
        }
        assertTrue(fixture.isSaved(running), "the download that finished meanwhile was deleted")
    }

    private fun selectAll() {
        click(hasText("Select"))
        click(hasText("Select All"))
    }

    /** Runs the page's own work between checks; waiting alone would leave it standing still. */
    private fun waitUntil(timeoutMs: Long = WAIT_MS, condition: () -> Boolean) = compose.waitUntil(timeoutMs) {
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

    private fun movie(id: Int, updatedAtMs: Long) =
        DownloadsPageFixture.running(id, DownloadMediaType.Movie, "Movie $id", updatedAtMs)

    private companion object {
        const val WAIT_MS = 10_000L
        const val NOTHING_HAPPENS_MS = 3_000L
    }
}
