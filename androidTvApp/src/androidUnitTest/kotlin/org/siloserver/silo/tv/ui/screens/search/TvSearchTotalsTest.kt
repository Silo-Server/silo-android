package org.siloserver.silo.tv.ui.screens.search

import android.content.ContextWrapper
import androidx.lifecycle.viewModelScope
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.*
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.api.CatalogApi
import org.siloserver.silo.network.api.PersonalDataApi
import org.siloserver.silo.repository.CatalogRepository
import org.siloserver.silo.repository.PersonalDataRepository
import org.siloserver.silo.tv.data.preferences.TvLibraryScopeStore
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class TvSearchTotalsTest {
    private val pages = mutableListOf<Parameters>()
    private var expireCursor = false
    private var audioAvailable = true

    @Test fun allCountsVisibleCardsAcrossHiddenPagesAndLoadMore() = search { vm ->
        val first = vm.uiState.value
        assertEquals(listOf("box_set", "movie"), first.items.map { it.type })
        assertEquals(2, first.total)
        assertFalse(first.totalExact)
        assertTrue(first.hasMore)
        assertEquals(1, first.people.size)

        vm.loadMore()
        advanceUntilIdle()
        val last = vm.uiState.value
        assertEquals(listOf("box_set", "movie", "series"), last.items.map { it.type })
        assertEquals(3, last.total)
        assertTrue(last.totalExact)
        assertFalse(last.hasMore)
        assertEquals(listOf(null, "visible", "next", "end"), pages.map { it["cursor"] })
        assertEquals(List(4) { "true" }, pages.map { it["skip_total"] })
    }

    @Test fun typedFiltersKeepServerTotalsUntilAccessChangesForceAll() = search { vm ->
        for (filter in listOf(TvSearchMediaType.Movies, TvSearchMediaType.Series, TvSearchMediaType.Audiobooks)) {
            vm.onMediaTypeChanged(filter)
            advanceUntilIdle()
            assertEquals(filter.wire, pages.last()["type"])
            assertNull(pages.last()["cursor"])
            assertEquals("false", pages.last()["skip_total"])
            assertEquals(if (filter == TvSearchMediaType.Movies) 3 else 2, vm.uiState.value.total)
            assertEquals(filter != TvSearchMediaType.Series, vm.uiState.value.totalExact)
            vm.loadMore()
            advanceUntilIdle()
            assertEquals("next", pages.last()["cursor"])
            assertEquals("false", pages.last()["skip_total"])
            assertFalse(vm.uiState.value.hasMore)
        }
        audioAvailable = false
        vm.refreshForAccessChange()
        advanceUntilIdle()
        assertEquals(TvSearchMediaType.All, vm.uiState.value.mediaType)
        assertNull(pages.last()["type"])
        assertEquals("true", pages.last()["skip_total"])
    }

    @Test fun resubmittingAfterAnExpiredCursorStartsAllFromTheFirstPage() = search { vm ->
        expireCursor = true
        vm.loadMore()
        advanceUntilIdle()
        assertNotNull(vm.uiState.value.error)
        expireCursor = false
        vm.submitSearch()
        advanceUntilIdle()
        assertNull(vm.uiState.value.error)
        assertEquals(2, vm.uiState.value.total)
        assertEquals(listOf(null, "visible", "next", null, "visible"), pages.map { it["cursor"] })
        assertTrue(pages.all { it["skip_total"] == "true" })
    }

    private fun search(check: suspend TestScope.(TvSearchViewModel) -> Unit) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val client = HttpClient(MockEngine(MockEngineConfig().apply {
            this.dispatcher = dispatcher
            addHandler { request ->
                val path = request.url.encodedPath
                val params = request.url.parameters
                if (path != "/api/v2/catalog") assertNull(params["skip_total"], path)
                when (path) {
                    "/api/v2/user/libraries" -> {
                        val audio = if (audioAvailable) """,{"id":"2","name":"Audio","type":"audiobook","sort_order":2}""" else ""
                        respond("""{"items":[{"id":"1","name":"Video","type":"mixed","sort_order":1,"box_sets_enabled":true}$audio]}""")
                    }
                    "/api/v2/catalog/search/capabilities" ->
                        respond("""{"revision":"1","state":"available","provider":"postgres","people_media_scope":true}""")
                    "/api/v2/catalog/people" -> respond("""{"items":[{"id":"1","name":"Person"}]}""")
                    "/api/v2/catalog/box-sets" -> respond("""{"items":[{"id":"1","library_id":"1","title":"Set"}]}""")
                    "/api/v2/catalog" -> {
                        pages += params
                        val cursor = params["cursor"]
                        if (expireCursor && cursor == "next") {
                            respond("""{"type":"invalid_cursor","title":"Expired","status":400}""", HttpStatusCode.BadRequest)
                        } else {
                            val filter = params["type"]
                            val (type, next) = when {
                                filter != null -> filter to if (cursor == null) "next" else null
                                cursor == null -> "ebook" to "visible"
                                cursor == "visible" -> "movie" to "next"
                                cursor == "next" -> "ebook" to "end"
                                else -> "series" to null
                            }
                            val page = if (next == null) """{"has_more":false}""" else """{"has_more":true,"next_cursor":"$next"}"""
                            val skip = params["skip_total"] == "true"
                            val exact = !skip && filter != "series"
                            val total = if (skip) 0 else if (filter == null) 4 else 2
                            respond("""{"items":[{"content_id":"$type-$cursor","title":"Title","type":"$type"}],
                                "total":$total,"total_exact":$exact,"page":$page,"window_cursor":"window"}""")
                        }
                    }
                    else -> error(path)
                }
            }
        }))
        val vm = TvSearchViewModel(
            CatalogRepository(CatalogApi(client), requestDispatcher = dispatcher),
            PersonalDataRepository(PersonalDataApi(client)),
            TvLibraryScopeStore(ContextWrapper(null), TokenManagerImpl()),
        )
        try {
            advanceUntilIdle()
            vm.onQueryChanged("title")
            advanceUntilIdle()
            check(vm)
        } finally {
            vm.viewModelScope.cancel()
            client.close()
            advanceUntilIdle()
            Dispatchers.resetMain()
        }
    }
}
