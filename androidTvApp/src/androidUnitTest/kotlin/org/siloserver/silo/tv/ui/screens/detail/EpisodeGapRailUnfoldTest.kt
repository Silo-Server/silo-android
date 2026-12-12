package org.siloserver.silo.tv.ui.screens.detail

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.common.episodegaps.EpisodeGapRail
import org.siloserver.silo.common.episodegaps.rememberEpisodeGapRail
import org.siloserver.silo.model.catalog.EpisodeListItem
import org.siloserver.silo.model.catalog.EpisodeRailEntry
import org.siloserver.silo.model.catalog.ItemDetail
import org.siloserver.silo.model.catalog.Season
import org.siloserver.silo.model.catalog.UnavailableSeason
import org.siloserver.silo.model.feature.RequestsFeatureStore
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.api.CatalogApi
import org.siloserver.silo.network.api.DefaultRequestsApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.repository.CatalogRepository
import org.siloserver.silo.repository.RequestsRepository
import org.siloserver.silo.viewmodel.EpisodeGapsController
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Unfolded runs on a series rail: TV's continuous rail keeps a run unfolded
 * while focus moves into its season; the phone's one-season rail folds it
 * back when another season is picked.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class EpisodeGapRailUnfoldTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val series = ItemDetail(contentId = "series", type = "series", title = "Show")
    private val season1 = Season(contentId = "season-1", seasonNumber = 1)
    private val season2 = Season(contentId = "season-2", seasonNumber = 2)

    private fun episode(id: String, season: Int, number: Int, airDate: String? = null) =
        EpisodeListItem(contentId = id, seasonNumber = season, episodeNumber = number, airDate = airDate)

    private fun controller(): EpisodeGapsController {
        val json = headersOf(HttpHeaders.ContentType, "application/json")
        // Season 2 opens with four missing episodes: one stack before S02E05.
        val season2Gaps = (1..4).joinToString(",") {
            """{"content_id":"s2m$it","season_number":2,"episode_number":$it,"air_date":"2020-01-0$it"}"""
        }
        val client = HttpClient(MockEngine { request ->
            val path = request.url.encodedPath
            val body = when {
                path == "/api/v2/capabilities/unavailable-episodes" -> """{"state":"available"}"""
                path.endsWith("/season-2/unavailable-episodes") -> """{"items":[$season2Gaps]}"""
                path.endsWith("/unavailable-episodes") -> """{"items":[]}"""
                path == "/api/v2/requests/status" -> """{"requests_enabled":false,"allowed":true,"state":"available"}"""
                else -> error("unexpected $path")
            }
            respond(body, HttpStatusCode.OK, json)
        }) { install(ContentNegotiation) { json(SiloJson) } }
        val requests = RequestsRepository(DefaultRequestsApi(client, ApiV2Gate.Unrestricted))
        return EpisodeGapsController(
            CatalogRepository(CatalogApi(client)),
            requests,
            RequestsFeatureStore(requests),
            CoroutineScope(SupervisorJob() + Dispatchers.Main),
            today = { "2026-12-09" },
        )
    }

    private fun EpisodeGapRail?.unfolded() = this?.entries.orEmpty().any { it is EpisodeRailEntry.Fold }

    /**
     * The reads answer off the main thread; waitUntil alone doesn't run the
     * main looper they resume on, so idle it between checks.
     */
    private fun awaitStack(rail: () -> EpisodeGapRail?) {
        repeat(100) {
            composeRule.waitForIdle()
            if (rail()?.entries.orEmpty().any { it is EpisodeRailEntry.Stack }) return
            Thread.sleep(50)
        }
        error("the stack never showed: ${rail()?.entries?.map { it.key }}")
    }

    private fun unfoldTheStack(rail: () -> EpisodeGapRail?) {
        awaitStack(rail)
        composeRule.runOnIdle {
            val stack = rail()!!.entries.filterIsInstance<EpisodeRailEntry.Stack>().single()
            rail()!!.toggleRun(stack.run)
        }
        composeRule.waitForIdle()
        assertTrue(rail().unfolded())
    }

    @Test
    fun aRunUnfoldedOnTheContinuousRailStaysUnfoldedAsFocusSelectsItsSeason() {
        val gaps = controller()
        var selected by mutableStateOf(season1)
        var rail: EpisodeGapRail? = null
        composeRule.setContent {
            rail = rememberEpisodeGapRail(
                series = series,
                season = selected,
                episodes = listOf(episode("s1e1", 1, 1), episode("s2e5", 2, 5)),
                episodesLoading = false,
                controller = gaps,
                railSeasons = listOf(season1, season2),
                prefetch = listOf(season2),
                unfoldResetKey = listOf(season1.contentId, season2.contentId),
            )
        }
        unfoldTheStack { rail }

        // Focus reaching S02E05 selects season 2: the run behind it stays open.
        composeRule.runOnIdle { selected = season2 }
        composeRule.waitForIdle()
        assertTrue(rail.unfolded())
    }

    @Test
    fun aOneSeasonRailFoldsItsRunsWhenAnotherSeasonIsPicked() {
        val gaps = controller()
        var selected by mutableStateOf(season2)
        var rail: EpisodeGapRail? = null
        composeRule.setContent {
            rail = rememberEpisodeGapRail(
                series = series,
                season = selected,
                episodes = if (selected == season2) listOf(episode("s2e5", 2, 5)) else listOf(episode("s1e1", 1, 1)),
                episodesLoading = false,
                controller = gaps,
            )
        }
        unfoldTheStack { rail }

        composeRule.runOnIdle { selected = season1 }
        composeRule.waitForIdle()
        composeRule.runOnIdle { selected = season2 }
        awaitStack { rail }
        assertTrue(!rail.unfolded())
    }

    @Test
    fun aContinuousRailMarksSkippedSeasonsWhenNoEpisodeIsMissing() {
        val gaps = controller()
        val season5 = Season(contentId = "season-5", seasonNumber = 5)
        val skipped = (2..4).map { UnavailableSeason(contentId = "season-$it", seasonNumber = it, state = "missing") }
        var rail: EpisodeGapRail? = null
        composeRule.setContent {
            rail = rememberEpisodeGapRail(
                series = series,
                season = season1,
                episodes = listOf(episode("s1e1", 1, 1), episode("s5e1", 5, 1)),
                episodesLoading = false,
                controller = gaps,
                railSeasons = listOf(season1, season5),
                missingSeasons = skipped,
            )
        }
        composeRule.waitForIdle()
        assertEquals(listOf("s1e1", "season-gap:season-2", "s5e1"), rail?.entries?.map { it.key })
    }
}
