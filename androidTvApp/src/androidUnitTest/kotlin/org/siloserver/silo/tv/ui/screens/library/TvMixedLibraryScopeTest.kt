package org.siloserver.silo.tv.ui.screens.library

import org.siloserver.silo.repository.PersonalDataRepository
import org.siloserver.silo.network.api.PersonalDataApi
import org.siloserver.silo.model.book.stateId
import org.siloserver.silo.domain.MediaActionsCoordinator
import androidx.lifecycle.ViewModelStore
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.siloserver.silo.network.*
import org.siloserver.silo.network.api.*
import org.siloserver.silo.network.apiv2.*
import org.siloserver.silo.repository.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class TvMixedLibraryScopeTest {
    @Test fun seriesShelfRefillsPastMoviesAndBrowseKeepsItsScope() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val owner = AuthScopeSnapshot("server", "profile", "https://example.invalid", "pin", identityGeneration = 1)
        val tokens = object : TokenManager by TokenManagerImpl() {
            override suspend fun snapshotCurrentScope() = owner
        }
        val sectionCursors = mutableListOf<String?>()
        val browseTypes = mutableListOf<String?>()
        val client = HttpClient(MockEngine(MockEngineConfig().apply {
            this.dispatcher = dispatcher
            addHandler { request ->
                val body = when {
                    request.url.encodedPath.endsWith("/sections") -> """{"sections":[{"id":"recent","title":"Recent","section_type":"recently_added","item_limit":1,"total_count":2,"items":[{"content_id":"film","type":"movie","title":"Film"}]}]}"""
                    request.url.encodedPath.endsWith("/filters") -> """{"genres":[],"studios":[],"networks":[],"countries":[],"original_languages":[],"content_ratings":[],"authors":[],"narrators":[],"series":[]}"""
                    request.url.parameters["source"] == "section" -> {
                        assertNull(request.url.parameters["type"], "Sections reject a type overlay")
                        assertNull(request.url.parameters["match"], "Sections reject even the default match overlay")
                        assertEquals("library", request.url.parameters["scope"])
                        assertEquals("7", request.url.parameters["library_id"])
                        assertEquals("recent", request.url.parameters["section_id"])
                        val cursor = request.url.parameters["cursor"]; sectionCursors += cursor
                        if (cursor == null) page("film", "movie", "next") else page("show", "series")
                    }
                    else -> {
                        browseTypes += request.url.parameters["type"]
                        assertEquals("7", request.url.parameters["library_id"])
                        page("show", "series")
                    }
                }
                respond(body, headers = headersOf(HttpHeaders.ContentType, "application/json"))
            }
        })) { install(ContentNegotiation) { json(SiloJson) } }
        val store = ViewModelStore()
        try {
            val sections = SectionRepository(SectionApi(client, sectionItems = LibrarySectionItemsV2Api(client, tokens, ApiV2Gate.Unrestricted)))
            val vm = TvLibraryDetailViewModel(sections, CatalogRepository(CatalogApi(client)), 7, "Anime", "mixed", "series")
            store.put("series", vm)
            advanceUntilIdle()
            assertEquals(listOf(null, "next"), sectionCursors)
            assertEquals(listOf("show"), vm.uiState.value.sections.single().items.map { it.contentId })
            vm.onTabSelected(TvLibraryTab.Browse); advanceUntilIdle()
            vm.onSortKeySelected(TvLibrarySortOption.Title); advanceUntilIdle()
            assertEquals(listOf<String?>("series", "series"), browseTypes)
            assertEquals(listOf("show"), vm.uiState.value.browseItems.map { it.contentId })
        } finally { store.clear(); client.close(); Dispatchers.resetMain() }
    }

    /** The card is an edition; its book is the favorite, and what the card shows as one. */
    @Test fun aContinueCardOfABookIsSavedAsItsBook() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val owner = AuthScopeSnapshot("server", "profile", "https://example.invalid", "pin")
        val tokens = object : TokenManager by TokenManagerImpl() {
            override suspend fun snapshotCurrentScope() = owner
        }
        val client = HttpClient(MockEngine(MockEngineConfig().apply {
            this.dispatcher = dispatcher
            addHandler {
                respond(
                    """{"sections":[{"id":"cl","title":"Continue Listening","section_type":"continue_watching","item_limit":1,"total_count":1,"items":[{"content_id":"audio-1","work_id":"book-1","type":"audiobook","title":"Book"}]}]}""",
                    headers = headersOf(HttpHeaders.ContentType, "application/json"),
                )
            }
        })) { install(ContentNegotiation) { json(SiloJson) } }
        val store = ViewModelStore()
        try {
            val sections = SectionRepository(SectionApi(client, sectionItems = LibrarySectionItemsV2Api(client, tokens, ApiV2Gate.Unrestricted)))
            val actions = MediaActionsCoordinator(PersonalDataRepository(PersonalDataApi(client)))
            val vm = TvLibraryDetailViewModel(sections, CatalogRepository(CatalogApi(client)), 7, "Books", "books", mediaActions = actions)
            store.put("books", vm)
            advanceUntilIdle()

            val card = vm.uiState.value.sections.single().items.single()
            vm.toggleFavorite(card.stateId, true)
            vm.toggleWatchlist(card.stateId, true)

            assertEquals(listOf("book-1", "book-1"), actions.memberships.actions.value.keys.map { it.itemId })
        } finally { store.clear(); client.close(); Dispatchers.resetMain() }
    }

    /** A server without books has libraries of audiobooks, and another listing of their authors. */
    @Test fun theAuthorsOfALibraryComeFromTheListingItsServerHas() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val asked = mutableListOf<Pair<String, String?>>()
        val client = HttpClient(MockEngine(MockEngineConfig().apply {
            this.dispatcher = dispatcher
            addHandler { request ->
                val groups = request.url.parameters["group_by"] != null
                if (groups) asked += request.url.encodedPath to request.url.parameters["type"]
                respond(
                    if (groups) """{"items":[{"name":"An Author","item_count":2}],"page":{"has_more":false},"total":1,"total_exact":true}""" else """{"sections":[]}""",
                    headers = headersOf(HttpHeaders.ContentType, "application/json"),
                )
            }
        })) { install(ContentNegotiation) { json(SiloJson) } }
        val store = ViewModelStore()
        try {
            for (libraryType in listOf("audiobooks", "books")) {
                val vm = TvLibraryDetailViewModel(SectionRepository(SectionApi(client)), CatalogRepository(CatalogApi(client)), 7, "Library", libraryType)
                store.put(libraryType, vm)
                vm.onTabSelected(TvLibraryTab.Authors)
                advanceUntilIdle()
                assertEquals(listOf("An Author"), vm.uiState.value.audiobookGroups.map { it.name })
            }
            assertEquals(listOf("/api/v2/catalog/audiobook-groups" to null, "/api/v2/catalog/book-groups" to "audiobook"), asked)
        } finally { store.clear(); client.close(); Dispatchers.resetMain() }
    }

    private fun page(id: String, type: String, next: String? = null) =
        """{"items":[{"content_id":"$id","type":"$type","title":"$id"}],"page":{"has_more":${next != null},"next_cursor":${next?.let { "\"$it\"" } ?: "null"}},"total":2,"total_exact":true,"window_cursor":"window"}"""
}
