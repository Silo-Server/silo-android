package org.siloserver.silo.viewmodel

import androidx.lifecycle.ViewModelStore
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.siloserver.silo.domain.MediaActionsCoordinator
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.DefaultIdentityTransitionBarrier
import org.siloserver.silo.network.DurableLoginAuthority
import org.siloserver.silo.network.IdentityTransitionKind
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.api.PersonalDataApi
import org.siloserver.silo.network.api.RecommendationApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.network.apiv2.DiscoverV2Api
import org.siloserver.silo.network.apiv2.TasteProfileV2Api
import org.siloserver.silo.repository.PersonalDataRepository
import org.siloserver.silo.repository.RecommendationRepository
import org.siloserver.silo.repository.port.MembershipPort
import org.siloserver.silo.repository.port.NoOpUserItemStatePort
import org.siloserver.silo.repository.port.PersonalWrite
import org.siloserver.silo.repository.port.PersonalWriteHandle
import org.siloserver.silo.repository.port.UserItemStatePort
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The For You card menu: a change shows at once and never outlives a failed write or its profile. */
@OptIn(ExperimentalCoroutinesApi::class)
class RecommendationsCardActionsTest {
    private val barrier = DefaultIdentityTransitionBarrier()
    private val owner = AuthScopeSnapshot(
        "server", "profile", "https://example.invalid", "pin", identityGeneration = barrier.generation.value,
    )
    private val tokens = object : TokenManager by TokenManagerImpl() {
        override suspend fun snapshotCurrentScope(): AuthScopeSnapshot = owner
    }
    private val writes = object : UserItemStatePort by NoOpUserItemStatePort {
        override suspend fun beginPersonalWrite(command: PersonalWrite) = PersonalWriteHandle(1, owner, command)
    }
    private val memberships = object : MembershipPort {
        override suspend fun read(authority: DurableLoginAuthority, itemId: String, kind: MembershipPort.Kind) =
            ApiResult.Success(false)
        override suspend fun pending(authority: DurableLoginAuthority, limit: Int) = emptyList<MembershipPort.Command>()
        override suspend fun hasLegacyQuarantine() = false
        override suspend fun dispatch(limit: Int) = emptyList<MembershipPort.Completion>()
        override suspend fun readyCount() = 0
        override suspend fun captureAuthority() = DurableLoginAuthority("login", owner)
        override suspend fun record(
            authority: DurableLoginAuthority, itemId: String, kind: MembershipPort.Kind, present: Boolean,
        ) = MembershipPort.Command(1, authority, itemId, kind, present)
        override suspend fun send(command: MembershipPort.Command) =
            MembershipPort.Completion(MembershipPort.Disposition.ACKNOWLEDGED, mayPublish = true)
        override suspend fun reconcile(command: MembershipPort.Command) = send(command)
        override suspend fun projection(authority: DurableLoginAuthority, itemId: String, kind: MembershipPort.Kind) = null
    }

    /** Held open so a test can look at the card while the write is on its way. */
    private val writeAnswer = CompletableDeferred<HttpStatusCode>()
    private var watchedOnServer = false
    private var discoverReads = 0

    @Test
    fun watchedShowsAtOnceAndStaysOnceTheServerConfirms() = scenario { vm ->
        vm.setWatched("movie", true)
        runCurrent()
        assertEquals(true, vm.card().userState?.played)

        watchedOnServer = true
        writeAnswer.complete(HttpStatusCode.NoContent)
        runCurrent()
        assertEquals(true, vm.card().userState?.played)
        assertEquals(2, discoverReads)
    }

    @Test
    fun aFailedWatchedWritePutsTheCardBack() = scenario { vm ->
        vm.setWatched("movie", true)
        runCurrent()
        assertEquals(true, vm.card().userState?.played)

        writeAnswer.complete(HttpStatusCode.InternalServerError)
        runCurrent()
        assertEquals(false, vm.card().userState?.played)
        assertEquals(1, discoverReads)
    }

    @Test
    fun aConfirmedFavoriteAndWatchlistChangeShowOnTheCard() = scenario { vm ->
        vm.toggleFavorite("movie", true)
        vm.toggleWatchlist("movie", true)
        runCurrent()

        assertEquals(true, vm.card().userState?.isFavorite)
        assertEquals(true, vm.card().userState?.inWatchlist)
    }

    @Test
    fun aProfileChangeDuringTheWriteDropsTheRowsAndTheChange() = scenario { vm ->
        vm.setWatched("movie", true)
        runCurrent()

        barrier.changing(IdentityTransitionKind.PROFILE_SWITCH) { }
        writeAnswer.complete(HttpStatusCode.NoContent)
        runCurrent()
        assertTrue(vm.uiState.value.sections.isEmpty())
        assertTrue(vm.uiState.value.rowsOutdated)
        assertEquals(1, discoverReads)
    }

    private fun RecommendationsViewModel.card() = uiState.value.sections.single().items.single()

    private fun scenario(block: suspend TestScope.(RecommendationsViewModel) -> Unit) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val json = headersOf(HttpHeaders.ContentType, "application/json")
        val client = HttpClient(MockEngine(MockEngineConfig().apply {
            this.dispatcher = dispatcher
            addHandler { request ->
                when (request.url.encodedPath) {
                    "/api/v2/recommendations/taste-profile" ->
                        respond("""{"top_genres":[],"favorite_directors":[],"signal_counts":{}}""", HttpStatusCode.OK, json)
                    "/api/v2/recommendations/discover" -> {
                        discoverReads++
                        respond(
                            """{"items":[{"type":"movie","title":"For You","kind":"for-you-main","items":[{"content_id":"movie","type":"movie","title":"Movie","user_state":{"played":$watchedOnServer,"is_favorite":false,"in_watchlist":false}}]}],"page":{"has_more":false}}""",
                            HttpStatusCode.OK,
                            json,
                        )
                    }
                    else -> {
                        assertEquals("/api/v2/watched/movie", request.url.encodedPath)
                        val status = writeAnswer.await()
                        respond(if (status == HttpStatusCode.NoContent) "" else "{}", status, json)
                    }
                }
            }
        }))
        val store = ViewModelStore()
        try {
            val personal = PersonalDataRepository(
                PersonalDataApi(client, tokenManager = tokens),
                writes,
                identityTransitions = barrier,
                membershipPort = memberships,
            )
            val vm = RecommendationsViewModel(
                RecommendationRepository(
                    RecommendationApi(
                        client,
                        taste = TasteProfileV2Api(client, tokens, ApiV2Gate.Unrestricted),
                        discover = DiscoverV2Api(client, tokens, ApiV2Gate.Unrestricted),
                    ),
                ),
                mediaActions = MediaActionsCoordinator(personal),
            )
            store.put("recommendations", vm)
            runCurrent()
            block(vm)
        } finally {
            store.clear()
            client.close()
            Dispatchers.resetMain()
        }
    }
}
