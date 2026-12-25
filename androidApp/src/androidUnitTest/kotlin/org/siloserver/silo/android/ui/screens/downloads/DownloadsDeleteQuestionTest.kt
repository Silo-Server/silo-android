package org.siloserver.silo.android.ui.screens.downloads

import android.app.Application
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.performClick
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.android.ui.navigation.SoloPlayer
import org.siloserver.silo.common.downloads.DownloadWaitReasons
import org.siloserver.silo.common.pip.SiloPictureInPictureCoordinator
import org.siloserver.silo.model.download.DownloadMediaType
import kotlin.test.assertTrue
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job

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
        // A running row asks what it waits for.
        startKoin {
            modules(
                module {
                    single { DownloadWaitReasons.create(ApplicationProvider.getApplicationContext()) }
                    // The page watches for a small video's end.
                    single { SoloPlayer(fixture.servers, SiloPictureInPictureCoordinator()) { false } }
                },
            )
        }
        fixture = DownloadsPageFixture(tmp)
    }

    @After
    fun closeDatabase() {
        fixture.close()
        stopKoin()
    }

    @Test
    fun deletingRunningDownloadsKeepsTheOneThatFinishedMeanwhile() {
        val finishes = episode(1, season = 1)
        val stays = episode(2, season = 1)
        fixture.save(finishes)
        fixture.save(stays)
        fixture.finish(episode(3, season = 2))
        val page = fixture.viewModel()
        compose.setContent { DownloadsScreen(onItemClick = {}, viewModel = page, monitoredViewModel = fixture.monitoredSeries()) }

        click(hasContentDescription("Delete all in Downloading"))
        waitFor(hasText("Delete 2 Downloads"))
        fixture.finish(finishes)
        waitUntil { page.uiState.value.sections.flatMap { it.entries }.flatMap { it.items() }.count { it.isComplete } == 2 }
        click(hasText("Delete 2 Downloads"))

        // Deletes run in list order, and the finished download is first: once the
        // other one is gone, it has had its turn.
        waitUntil { page.uiState.value.sections.flatMap { it.recordIds }.none { it == stays.record.id } }
        assertTrue(fixture.isSaved(finishes), "the download that finished meanwhile was deleted")

        // The page is still tidying up, and the database closes next.
        page.viewModelScope.cancel()
        waitUntil { page.viewModelScope.coroutineContext.job.isCompleted }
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
