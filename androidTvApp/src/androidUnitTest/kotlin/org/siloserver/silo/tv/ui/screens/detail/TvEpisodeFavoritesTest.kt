package org.siloserver.silo.tv.ui.screens.detail

import androidx.lifecycle.viewModelScope
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.siloserver.silo.domain.settings.ProfileSettingsController
import org.siloserver.silo.network.*
import org.siloserver.silo.network.api.*
import org.siloserver.silo.network.apiv2.*
import org.siloserver.silo.repository.*
import org.siloserver.silo.repository.port.MembershipPort
import org.siloserver.silo.tv.testing.FakePlayerSettingsStore
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class TvEpisodeFavoritesTest {
    @Test fun oneBatchSharesDiscoveryWithCollectionsAndFocusSkipsPendingAndKnownEpisodes() = runDetail {
        val release = CompletableDeferred<Unit>()
        answer = { release.await(); cards(it) }
        advanceUntilIdle()
        assertEquals(listOf(ids), batches)
        vm.onSeriesEpisodeActivated("e1")
        advanceUntilIdle()
        release.complete(Unit)
        advanceUntilIdle()
        assertEquals(ids.associateWith { it == "e2" }, states)
        vm.onSeriesEpisodeActivated("e2")
        advanceUntilIdle()
        assertEquals(1, discovery)
        assertEquals(listOf(ids), batches)
        assertTrue(reads.isEmpty())
    }

    @Test fun distinctIdsLoadOneChunkAtATimeAndPublishBeforeTheNextAnswer() = runDetail {
        ids = (1..205).map { "e$it" } + listOf("e1", "")
        val release = CompletableDeferred<Unit>()
        answer = { if ("e101" in it) release.await(); cards(it) }
        advanceUntilIdle()
        assertEquals(listOf(100, 100), batches.map { it.size })
        assertEquals(ids.take(100).toSet(), states.keys)
        release.complete(Unit)
        advanceUntilIdle()
        assertEquals(ids.take(205).chunked(100), batches)
        assertEquals(205, states.size)
    }

    @Test fun missingAmbiguousAndMalformedAnswersRetryWithoutLosingVisibleRevalidation() = runDetail {
        ids = ids.take(7)
        answer = {
            """{"items":[
                {"content_id":"e2","user_state":{"is_favorite":true}},
                {"content_id":"e1","user_state":{"is_favorite":false}},
                {"content_id":"e3","user_state":{}},
                {"content_id":"e4"},
                {"content_id":"e5","user_state":{"is_favorite":"false"}},
                {"content_id":"e6","user_state":{"is_favorite":false}},
                {"content_id":"e6","user_state":{"is_favorite":true}},
                {"content_id":"other","user_state":{"is_favorite":true}}
            ],"missing_ids":["e7"]}"""
        }
        advanceUntilIdle()
        assertEquals(mapOf("e2" to true, "e1" to false), states)
        TvFavoriteRevalidationSession.markChanged("e2")
        answer = { cards(it - "e2") }
        vm.refreshOnReturn()
        advanceUntilIdle()
        assertEquals(ids.drop(1), batches.last())
        assertEquals(true, states["e2"])
        answer = { cards(it, favorite = null) }
        vm.refreshOnReturn()
        advanceUntilIdle()
        assertEquals(listOf("e2"), batches.last())
        assertEquals(false, states["e2"])
        vm.refreshOnReturn()
        advanceUntilIdle()
        assertEquals(3, batches.size)
        assertTrue(reads.isEmpty())
    }

    @Test fun overloadStopsThePassWithoutExpandingItIntoIndividualReads() = runDetail {
        ids = (1..101).map { "e$it" }
        discoveryStatus = HttpStatusCode.ServiceUnavailable
        advanceUntilIdle()
        assertTrue(batches.isEmpty())
        assertTrue(states.isEmpty())
        discoveryStatus = HttpStatusCode.OK
        batchStatus = HttpStatusCode.TooManyRequests
        vm.refreshOnReturn()
        advanceUntilIdle()
        assertEquals(listOf(ids.take(100)), batches)
        assertTrue(states.isEmpty())
        batchStatus = HttpStatusCode.OK
        vm.refreshOnReturn()
        advanceUntilIdle()
        assertEquals(listOf(100, 100, 1), batches.map { it.size })
        assertEquals(ids.toSet(), states.keys)
        assertTrue(reads.isEmpty())
    }

    // The focused card's menu can open, so it must not offer to add a favorite.
    @Test fun aFailedDiscoveryLeavesOneReadPerFocusedCard() = focusOnAFailingServer {
        discoveryStatus = HttpStatusCode.ServiceUnavailable
    }

    @Test fun aFailedBatchLeavesOneReadPerFocusedCard() = focusOnAFailingServer {
        batchStatus = HttpStatusCode.NotFound
    }

    private fun focusOnAFailingServer(fail: () -> Unit) = runDetail {
        fail()
        advanceUntilIdle()
        assertTrue(reads.isEmpty())
        val asked = discovery + batches.size
        for (id in listOf("e2", "e3", "e4", "e2")) {
            vm.onSeriesEpisodeActivated(id)
            advanceUntilIdle()
        }
        assertEquals(listOf("e2", "e3", "e4"), reads)
        assertEquals(mapOf("e2" to true, "e3" to false, "e4" to false), states)
        assertEquals(asked, discovery + batches.size)
        // The next season load tries the batch again.
        discoveryStatus = HttpStatusCode.OK
        batchStatus = HttpStatusCode.OK
        vm.onSeasonSelected(2)
        advanceUntilIdle()
        assertEquals(false, states["second"])
        assertEquals(3, reads.size)
    }

    @Test fun aChoiceMadeDuringTheBatchIsNotReadAgain() = runDetail {
        val release = CompletableDeferred<Unit>()
        answer = { release.await(); cards(it) }
        advanceUntilIdle()
        vm.onSeriesEpisodeActivated("e1")
        vm.onSetEpisodeFavorite("e1", true)
        advanceUntilIdle()
        release.complete(Unit)
        advanceUntilIdle()
        assertTrue(reads.isEmpty())
        assertNotEquals(false, states["e1"])
    }

    @Test fun aCardFocusedWhileTheBatchFailsStillReadsItsFlag() = runDetail {
        val release = CompletableDeferred<Unit>()
        batchStatus = HttpStatusCode.ServiceUnavailable
        answer = { release.await(); cards(it) }
        advanceUntilIdle()
        vm.onSeriesEpisodeActivated("e1")
        vm.onSeriesEpisodeActivated("e2")
        advanceUntilIdle()
        assertTrue(reads.isEmpty())
        release.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf("e2"), reads)
        assertEquals(mapOf("e2" to true), states)
        assertEquals(listOf(ids), batches)
    }

    @Test fun olderServersKeepTheSixRequestWindowAndInterpretIndividual404sAsAbsent() = runDetail {
        advertise = false
        secondIds = listOf("e25", "e26")
        val release = CompletableDeferred<Unit>()
        holdReads = release
        advanceUntilIdle()
        assertEquals(6, reads.size)
        release.complete(Unit)
        advanceUntilIdle()
        assertEquals(ids.associateWith { it == "e2" }, states)
        assertEquals(ids.size, reads.size)
        vm.onSeriesEpisodeActivated("e25")
        advanceUntilIdle()
        assertEquals(listOf("e25"), reads.drop(ids.size))
        discoveryStatus = HttpStatusCode.NotFound
        vm.refreshCollections()
        advanceUntilIdle()
        vm.onSeriesEpisodeActivated("e26")
        advanceUntilIdle()
        assertEquals(listOf("e25", "e26"), reads.drop(ids.size))
        assertTrue(batches.isEmpty())
    }

    @Test fun seasonSwitchDoesNotReuseAFailedCollectionsCapabilityCheck() = runDetail {
        advanceUntilIdle()
        discoveryStatus = HttpStatusCode.ServiceUnavailable
        vm.refreshCollections()
        advanceUntilIdle()
        assertEquals(2, discovery)
        discoveryStatus = HttpStatusCode.OK
        vm.onSeasonSelected(2)
        advanceUntilIdle()
        assertEquals(3, discovery)
        assertEquals(listOf(ids, secondIds), batches)
        assertTrue(reads.isEmpty())
    }

    @Test fun movingAlongTheRailBatchesThePrefetchedSeasonAndRechecksOnlyOffscreenChanges() = runDetail {
        secondIds = listOf("e25", "e26", "e27")
        advanceUntilIdle()
        vm.onSeriesEpisodeActivated("e25")
        advanceUntilIdle()
        vm.onSeriesEpisodeActivated("e26")
        advanceUntilIdle()
        assertEquals(listOf(ids, secondIds), batches)
        TvFavoriteRevalidationSession.markChanged("e1")
        vm.refreshOnReturn()
        advanceUntilIdle()
        assertFalse("e1" in states)
        vm.onSeriesEpisodeActivated("e2")
        advanceUntilIdle()
        assertEquals(listOf(ids, secondIds, listOf("e1")), batches)
    }

    @Test fun anInterveningFavoriteWinsAndTheNextReadReconcilesItsSharedBaseline() = runDetail {
        val release = CompletableDeferred<Unit>()
        answer = { release.await(); cards(it) }
        advanceUntilIdle()
        vm.onSetEpisodeFavorite("e1", true)
        advanceUntilIdle()
        release.complete(Unit)
        advanceUntilIdle()
        assertEquals(true, states["e1"])
        assertEquals(true, states["e2"])
        vm.refreshOnReturn()
        advanceUntilIdle()
        assertEquals(listOf("e1"), batches.last())
        assertEquals(false, states["e1"])
    }

    @Test fun aProfileSwitchStartsANewReadAndDiscardsTheOldAnswer() = runDetail {
        ids = (1..101).map { "e$it" }
        val release = CompletableDeferred<Unit>()
        answer = { release.await(); cards(it) }
        advanceUntilIdle()
        answer = { cards(it, favorite = "e1") }
        barrier.changing(IdentityTransitionKind.PROFILE_SWITCH) {
            owner = owner.copy(profileId = "next", identityGeneration = barrier.generation.value)
        }
        advanceUntilIdle()
        assertEquals(2, discovery)
        release.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf(ids.take(100)) + ids.chunked(100), batches)
        assertEquals(ids.associateWith { it == "e1" }, states)
    }

    @Test fun switchingSeasonsCancelsTheOldReadAndRevisitingRetriesIt() = runDetail {
        val release = CompletableDeferred<Unit>()
        var cancelled = false
        answer = {
            try {
                release.await()
                cards(it)
            } catch (e: CancellationException) {
                cancelled = true
                throw e
            }
        }
        advanceUntilIdle()
        answer = { cards(it) }
        vm.onSeasonSelected(2)
        advanceUntilIdle()
        release.complete(Unit)
        advanceUntilIdle()
        assertTrue(cancelled)
        assertEquals(mapOf("second" to false), states)
        vm.onSeasonSelected(1)
        advanceUntilIdle()
        assertEquals(listOf(ids, listOf("second"), ids), batches)
        assertEquals(true, states["e2"])
    }

    private fun cards(requested: List<String>, favorite: String? = "e2") =
        requested.reversed().joinToString(prefix = """{"items":[""", postfix = """],"missing_ids":[]}""") {
            """{"content_id":"$it","type":"episode","user_state":{"is_favorite":${it == favorite}}}"""
        }

    private val barrier = DefaultIdentityTransitionBarrier()
    private var owner = AuthScopeSnapshot("server", "first", "https://example.invalid", null)
    private val tokens = object : TokenManager by TokenManagerImpl() {
        override suspend fun snapshotCurrentScope() = owner
        override suspend fun getAccessTokenForScope(scope: AuthScopeSnapshot) = "fixture".takeIf { scope == owner }
    }
    private var advertise = true
    private var discoveryStatus = HttpStatusCode.OK
    private var batchStatus = HttpStatusCode.OK
    private var holdReads: CompletableDeferred<Unit>? = null
    private var answer: suspend (List<String>) -> String = { cards(it) }
    private var ids = (1..24).map { "e$it" }
    private var secondIds = listOf("second")
    private val reads = mutableListOf<String>()
    private val batches = mutableListOf<List<String>>()
    private var discovery = 0
    private lateinit var vm: TvItemDetailViewModel
    private val states get() = vm.uiState.value.episodeFavoriteStates

    private fun runDetail(test: suspend TestScope.() -> Unit) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        TvFavoriteRevalidationSession.reset()
        val client = HttpClient(MockEngine(MockEngineConfig().apply {
            this.dispatcher = dispatcher
            addHandler { request ->
                val path = request.url.encodedPath
                fun json(body: String, status: HttpStatusCode = HttpStatusCode.OK) =
                    respond(body, status, headers = headersOf(HttpHeaders.ContentType, "application/json"))
                when {
                    path == "/api/v2/catalog/items/series" -> json(
                        """{"content_id":"series","type":"series","title":"Series","cast":[],"crew":[],"versions":[],"subtitles":[]}""",
                    )
                    path == "/api/v2/catalog/series/series/seasons" -> json(
                        """{"items":[{"content_id":"s1","season_number":1,"title":"Season 1"},{"content_id":"s2","season_number":2,"title":"Season 2"}]}""",
                    )
                    path.endsWith("/episodes") -> {
                        val season = path.substringBeforeLast('/').substringAfterLast('/').toInt()
                        val episodes = if (season == 1) ids else secondIds
                        json(episodes.mapIndexed { i, id ->
                            """{"content_id":"$id","season_number":$season,"episode_number":${i + 1},"title":"Episode"}"""
                        }.joinToString(prefix = """{"items":[""", postfix = "]}"))
                    }
                    path == "/api/v2/catalog/search/capabilities" -> {
                        discovery++
                        val feature = if (advertise) ""","items_batch":true""" else ""
                        json("""{"revision":"1","state":"available","provider":"postgres"$feature}""", discoveryStatus)
                    }
                    path == "/api/v2/catalog/items/batch" -> {
                        assertEquals(HttpMethod.Post, request.method)
                        assertTrue(request.url.parameters.isEmpty())
                        assertEquals(owner, request.attributes[AuthScopeAttributeKey])
                        assertEquals(owner.profileId, request.headers["X-Profile-Id"])
                        val body = SiloJson.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                        assertEquals(setOf("ids"), body.keys)
                        val requested = body.getValue("ids").jsonArray.map { it.jsonPrimitive.content }
                        batches += requested
                        json(answer(requested), batchStatus)
                    }
                    path.startsWith("/api/v2/favorites/") && path != "/api/v2/favorites/series" -> {
                        assertEquals(HttpMethod.Get, request.method)
                        val id = path.substringAfterLast('/')
                        reads += id
                        holdReads?.await()
                        if (id == "e2") json("""{"item_id":"$id","added_at":"2026-01-01T00:00:00Z"}""")
                        else respond("", HttpStatusCode.NotFound)
                    }
                    else -> respond("", HttpStatusCode.NotFound)
                }
            }
        })) {
            install(ContentNegotiation) { json(SiloJson) }
            install(SiloAuthPlugin) { tokenManager = tokens }
        }
        try {
            val gate = ApiV2Gate.Unrestricted
            val port = TestMembershipPort(MembershipV2Api(client, gate, tokens))
            vm = TvItemDetailViewModel(
                catalogRepository = CatalogRepository(CatalogApi(client, CatalogV2Api(client, gate, tokens)),
                    identityTransitions = barrier, requestDispatcher = dispatcher),
                personalDataRepository = PersonalDataRepository(PersonalDataApi(client), identityTransitions = barrier, membershipPort = port),
                playerSettingsStore = FakePlayerSettingsStore(),
                profileRepository = ProfileRepository(ProfileApi(client, gate, tokens), tokens),
                profileSettings = ProfileSettingsController(SettingsRepository(SettingsApi(SettingsV2Api(client, tokens, gate)))),
                metadataAiRepository = MetadataAiRepository(DefaultMetadataAiApi(client, gate = gate)),
                contentId = "series",
                libraryId = 7,
                tokenManager = tokens,
                identityTransitions = barrier,
            )
            test()
        } finally {
            if (::vm.isInitialized) vm.viewModelScope.cancel()
            client.close()
            advanceUntilIdle()
            TvFavoriteRevalidationSession.reset()
            Dispatchers.resetMain()
        }
    }

    private inner class TestMembershipPort(val api: MembershipV2Api) : MembershipPort {
        override suspend fun captureAuthority() = DurableLoginAuthority("login", owner)
        override suspend fun read(authority: DurableLoginAuthority, itemId: String, kind: MembershipPort.Kind) =
            if (kind == MembershipPort.Kind.FAVORITE) api.favorite(itemId, authority.scope).map { it != null }
            else ApiResult.Success(false)
        override suspend fun readFavorites(authority: DurableLoginAuthority, itemIds: List<String>) =
            api.favorites(itemIds, authority.scope)
        override suspend fun record(authority: DurableLoginAuthority, itemId: String, kind: MembershipPort.Kind, present: Boolean) =
            MembershipPort.Command(1, authority, itemId, kind, present)
        override suspend fun send(command: MembershipPort.Command) = MembershipPort.Completion(MembershipPort.Disposition.ACKNOWLEDGED, true)
        override suspend fun pending(authority: DurableLoginAuthority, limit: Int) = emptyList<MembershipPort.Command>()
        override suspend fun hasLegacyQuarantine() = false
        override suspend fun dispatch(limit: Int) = emptyList<MembershipPort.Completion>()
        override suspend fun readyCount() = 0
        override suspend fun reconcile(command: MembershipPort.Command) = error("Unexpected reconciliation")
        override suspend fun projection(authority: DurableLoginAuthority, itemId: String, kind: MembershipPort.Kind) = null
    }
}
