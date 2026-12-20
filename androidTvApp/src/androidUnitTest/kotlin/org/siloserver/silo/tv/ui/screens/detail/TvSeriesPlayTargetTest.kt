package org.siloserver.silo.tv.ui.screens.detail

import androidx.lifecycle.viewModelScope
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.siloserver.silo.domain.settings.ProfileSettingsController
import org.siloserver.silo.network.DefaultIdentityTransitionBarrier
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.api.CatalogApi
import org.siloserver.silo.network.api.DefaultMetadataAiApi
import org.siloserver.silo.network.api.PersonalDataApi
import org.siloserver.silo.network.api.ProfileApi
import org.siloserver.silo.network.api.SettingsApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.network.apiv2.SettingsV2Api
import org.siloserver.silo.repository.CatalogRepository
import org.siloserver.silo.repository.MetadataAiRepository
import org.siloserver.silo.repository.PersonalDataRepository
import org.siloserver.silo.repository.ProfileRepository
import org.siloserver.silo.repository.SettingsRepository
import org.siloserver.silo.tv.testing.FakePlayerSettingsStore
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class TvSeriesPlayTargetTest {
    private val createdViewModels = mutableListOf<androidx.lifecycle.ViewModel>()

    private fun runDetailTest(block: suspend TestScope.() -> Unit) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            block()
        } finally {
            createdViewModels.forEach { it.viewModelScope.cancel() }
            createdViewModels.clear()
            advanceUntilIdle()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `series detail follows server play_content_id and play_season_number and refreshes on return`() = runDetailTest {
        var playContentId: String? = "ep-1-1"
        var playSeasonNumber: Int? = 1
        val viewModel = createSeriesViewModel(
            playContentId = { playContentId },
            playSeasonNumber = { playSeasonNumber },
        )

        viewModel.loadAll()
        advanceUntilIdle()

        assertEquals(1, viewModel.uiState.value.selectedSeason)
        assertEquals("ep-1-1", viewModel.uiState.value.nextUpEpisode?.contentId)

        // Enabling ui.next_up_rewatch changes the server play target to S01E02.
        playContentId = "ep-1-2"
        playSeasonNumber = 1
        viewModel.refreshOnReturn()
        advanceUntilIdle()

        assertEquals(1, viewModel.uiState.value.selectedSeason)
        assertEquals("ep-1-2", viewModel.uiState.value.nextUpEpisode?.contentId)

        // Advancing into Season 2 switches the auto-selected season and episode.
        playContentId = "ep-2-1"
        playSeasonNumber = 2
        viewModel.refreshOnReturn()
        advanceUntilIdle()

        assertEquals(2, viewModel.uiState.value.selectedSeason)
        assertEquals("ep-2-1", viewModel.uiState.value.nextUpEpisode?.contentId)

        // An explicit episode focus/selection is not overridden by server target refreshes.
        viewModel.onSeriesEpisodeActivated("ep-2-2")
        advanceUntilIdle()
        playContentId = "ep-1-1"
        playSeasonNumber = 1
        viewModel.refreshOnReturn()
        advanceUntilIdle()

        assertEquals(2, viewModel.uiState.value.selectedSeason)
        assertEquals("ep-2-2", viewModel.uiState.value.nextUpEpisode?.contentId)
    }

    @Test
    fun `series detail falls back to progress heuristic when server omits play target`() = runDetailTest {
        val viewModel = createSeriesViewModel(
            playContentId = { null },
            playSeasonNumber = { null },
        )

        viewModel.loadAll()
        advanceUntilIdle()

        assertEquals(1, viewModel.uiState.value.selectedSeason)
        assertEquals("ep-1-1", viewModel.uiState.value.nextUpEpisode?.contentId)
    }

    private fun TestScope.createSeriesViewModel(
        playContentId: () -> String?,
        playSeasonNumber: () -> Int?,
    ): TvItemDetailViewModel {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")
        val client = HttpClient(
            MockEngine(
                MockEngineConfig().apply {
                    this.dispatcher = dispatcher
                    addHandler { request ->
                        val path = request.url.encodedPath
                        when (path) {
                            "/api/v2/catalog/items/$SERIES_ID" -> {
                                val target = playContentId()?.let { ""","play_content_id":"$it"""" }.orEmpty()
                                val season = playSeasonNumber()?.let { ""","play_season_number":$it""" }.orEmpty()
                                respond(
                                    """{"content_id":"$SERIES_ID","type":"series","title":"Format Lab Series"$target$season,"cast":[],"crew":[],"versions":[],"subtitles":[]}""",
                                    HttpStatusCode.OK,
                                    jsonHeaders,
                                )
                            }
                            "/api/v2/catalog/series/$SERIES_ID/seasons" -> respond(
                                """{"items":[
                                    {"content_id":"season-1","season_number":1,"episode_count":2,"user_data":{"played":true,"watched_count":2,"unplayed_count":0}},
                                    {"content_id":"season-2","season_number":2,"episode_count":2,"user_data":{"played":true,"watched_count":2,"unplayed_count":0}}
                                ]}""",
                                HttpStatusCode.OK,
                                jsonHeaders,
                            )
                            "/api/v2/catalog/series/$SERIES_ID/seasons/1/episodes" -> respond(
                                """{"items":[
                                    {"content_id":"ep-1-1","season_number":1,"episode_number":1,"title":"Episode 1","user_data":{"played":true}},
                                    {"content_id":"ep-1-2","season_number":1,"episode_number":2,"title":"Episode 2","user_data":{"played":true}}
                                ]}""",
                                HttpStatusCode.OK,
                                jsonHeaders,
                            )
                            "/api/v2/catalog/series/$SERIES_ID/seasons/2/episodes" -> respond(
                                """{"items":[
                                    {"content_id":"ep-2-1","season_number":2,"episode_number":1,"title":"S2 E1","user_data":{"played":true}},
                                    {"content_id":"ep-2-2","season_number":2,"episode_number":2,"title":"S2 E2","user_data":{"played":true}}
                                ]}""",
                                HttpStatusCode.OK,
                                jsonHeaders,
                            )
                            else -> respond(
                                """{"content_id":"${path.substringAfterLast('/')}","type":"episode","title":"Episode","cast":[],"crew":[],"versions":[],"subtitles":[]}""",
                                HttpStatusCode.OK,
                                jsonHeaders,
                            )
                        }
                    }
                },
            ),
        ) { install(ContentNegotiation) { json(SiloJson) } }
        val tokenManager = TokenManagerImpl()
        return TvItemDetailViewModel(
            catalogRepository = CatalogRepository(CatalogApi(client), requestDispatcher = dispatcher),
            personalDataRepository = PersonalDataRepository(PersonalDataApi(client)),
            playerSettingsStore = FakePlayerSettingsStore(),
            profileRepository = ProfileRepository(ProfileApi(client, ApiV2Gate.Unrestricted), tokenManager),
            profileSettings = ProfileSettingsController(
                SettingsRepository(SettingsApi(SettingsV2Api(client, tokenManager, ApiV2Gate.Unrestricted))),
            ),
            metadataAiRepository = MetadataAiRepository(DefaultMetadataAiApi(client, gate = ApiV2Gate.Unrestricted)),
            contentId = SERIES_ID,
            tokenManager = tokenManager,
            identityTransitions = DefaultIdentityTransitionBarrier(),
        ).also { createdViewModels += it }
    }

    private companion object {
        const val SERIES_ID = "series-format-lab"
    }
}
