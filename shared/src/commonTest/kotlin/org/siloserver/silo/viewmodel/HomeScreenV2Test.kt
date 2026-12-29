package org.siloserver.silo.viewmodel

import org.siloserver.silo.network.apiv2.ApiV2Gate

import androidx.lifecycle.ViewModelStore
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.siloserver.silo.domain.MediaActionsCoordinator
import org.siloserver.silo.model.section.*
import org.siloserver.silo.network.*
import org.siloserver.silo.network.api.*
import org.siloserver.silo.network.apiv2.HomeSectionsV2Api
import org.siloserver.silo.repository.*
import org.siloserver.silo.repository.port.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class HomeScreenV2Test {
    private var owner = AuthScopeSnapshot("s", "p", "https://example.invalid", "pin", identityGeneration = 1)
    private val tokens = object : TokenManager by TokenManagerImpl() { override suspend fun snapshotCurrentScope() = owner }
    private var title = "Old"
    private var cards: String? = null
    private var unresolved = false
    private var failFallback = false
    private var failLayout = false
    private var fallbackReads = 0
    private var cacheWrites = 0
    private var cached: HomeCacheSnapshot? = null
    private var overlayHook: suspend () -> Unit = {}
    private var listHook: suspend () -> Unit = {}
    private val cache = object : HomeCachePort {
        override suspend fun getCachedHomeV2(owner: AuthScopeSnapshot): HomeCacheSnapshot? = cached
        override suspend fun cacheHomeV2(sections: List<ResolvedSection>, owner: AuthScopeSnapshot, artworkFingerprint: String?, readAtMs: Long, stillCurrent: () -> Boolean) { cacheWrites++; cached = HomeCacheSnapshot(sections, 1) }
    }
    private val layoutChanges = HomeLayoutChanges(cache)
    private val local = object : UserItemStatePort by NoOpUserItemStatePort {
        override suspend fun localPlaybackProgressForContent(contentIds: List<String>, includeSent: Boolean): Map<String, LocalPlaybackProgress> { overlayHook(); return emptyMap() }
    }
    private fun scenario(block: suspend TestScope.(HomeViewModel) -> Unit) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler); Dispatchers.setMain(dispatcher)
        val client = HttpClient(MockEngine(MockEngineConfig().apply {
            this.dispatcher = dispatcher
            addHandler { request ->
                val snapshotTitle = title
                val row = """{"id":"row/a","section_type":"continue_watching","title":"Row","total_count":1,"items":[${cards ?: """{"content_id":"movie:a","type":"movie","title":"$snapshotTitle"}"""}]}"""
                val fallback = request.url.encodedPath.endsWith("/items")
                val body = if (fallback) {
                    assertEquals("/api/v2/home/sections/row%2Fa/items", request.url.encodedPath)
                    fallbackReads++; row
                } else {
                    assertEquals("/api/v2/home/sections", request.url.encodedPath)
                    listHook()
                    if (unresolved) """{"sections":[{"id":"row/a","section_type":"continue_watching","title":"Row","total_count":1,"items":[]}]}"""
                    else """{"sections":[$row]}"""
                }
                respond(body, if ((fallback && failFallback) || (!fallback && failLayout)) HttpStatusCode.ServiceUnavailable else HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
            }
        }))
        val store = ViewModelStore()
        try {
            val repository = SectionRepository(SectionApi(client, home = HomeSectionsV2Api(client, tokens, ApiV2Gate.Unrestricted, decodeDispatcher = dispatcher)))
            val vm = HomeViewModel(repository, MediaActionsCoordinator(PersonalDataRepository(PersonalDataApi(client))), cache, local,
                homeLayoutChanges = layoutChanges)
            store.put("home", vm); block(vm)
        } finally { store.clear(); client.close(); Dispatchers.resetMain() }
    }
    @Test fun populatedAndFallbackReadsPreservePartialGoodHome() = scenario { vm ->
        runCurrent(); assertEquals(0, fallbackReads); assertEquals(1, cacheWrites)
        assertEquals("Old", vm.uiState.value.sections.single().items.single().title)
        unresolved = true; failFallback = true; title = "New"; vm.refresh(); runCurrent()
        assertEquals(1, fallbackReads); assertEquals(1, cacheWrites)
        assertEquals("Old", vm.uiState.value.sections.single().items.single().title)
        failFallback = false; vm.refresh(); runCurrent()
        assertEquals(2, fallbackReads); assertEquals(2, cacheWrites)
        assertEquals("New", vm.uiState.value.sections.single().items.single().title)
    }
    @Test fun latePinRefusesNetworkAndOverlayPublication() = scenario { vm ->
        listHook = { owner = owner.copy(profileToken = "new") }
        runCurrent(); assertTrue(vm.uiState.value.sections.isEmpty()); assertEquals(0, cacheWrites)
        listHook = {}; overlayHook = { owner = owner.copy(credentialEpoch = 2) }
        vm.refresh(); runCurrent(); assertTrue(vm.uiState.value.sections.isEmpty())
        assertFalse(vm.uiState.value.isRefreshing)
    }
    /** Nothing here saves a mark. */
    @Test fun aMarkThatFailsTakesBackItsOwnCardWithTheBooksProgress() = scenario { vm ->
        cards = """{"content_id":"audio-1","work_id":"book-1","type":"audiobook","title":"One","position_seconds":123.0},""" +
            """{"content_id":"book-2","type":"book","title":"Two","play_content_id":"ebook-2","book":{"formats":["ebook"],"format":"ebook","progress_ratio":0.4}}"""
        runCurrent()
        val asRead = vm.uiState.value.sections
        assertEquals(listOf(123.0, null), asRead.single().items.map { it.positionSeconds })

        vm.setWatched("audio-1", true)
        vm.setWatched("book-2", true)
        runCurrent()

        assertEquals(asRead, vm.uiState.value.sections)
    }

    @Test fun confirmedHideSurvivesAnOlderReadAndFailedRefresh() = scenario { vm ->
        runCurrent()
        val gate = CompletableDeferred<Unit>()
        listHook = { gate.await() }
        vm.refresh()
        runCurrent()
        val hidden = listOf(ProfileSectionSetting(id = "row/a", hidden = true))
        layoutChanges.confirmed(owner, hidden)
        runCurrent()
        assertTrue(vm.uiState.value.sections.isEmpty())
        assertTrue(cached!!.sections.isEmpty())
        listHook = {}
        failLayout = true
        gate.complete(Unit)
        advanceUntilIdle()
        assertTrue(vm.uiState.value.hasHiddenRows)
        assertNull(vm.uiState.value.error)
        assertTrue(vm.uiState.value.sections.isEmpty())
        assertTrue(cached!!.sections.isEmpty())
        failLayout = false
        vm.refresh()
        runCurrent()
        assertEquals("row/a", vm.uiState.value.sections.single().id)
        assertFalse(vm.uiState.value.hasHiddenRows)
    }
}
