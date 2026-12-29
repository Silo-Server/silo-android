package org.siloserver.silo.repository

import org.siloserver.silo.model.catalog.ItemDetail
import org.siloserver.silo.model.catalog.LeafItemUserData
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.DefaultIdentityTransitionBarrier
import org.siloserver.silo.network.IdentityTransitionKind
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.api.CatalogApi
import org.siloserver.silo.repository.port.CatalogCachePort
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Locks the cache-with-fallback contract on [CatalogRepository.getItemDetail]. */
class CatalogRepositoryDetailCacheTest {

    private class FakeCache(val preset: ItemDetail? = null) : CatalogCachePort {
        var cachedId: String? = null
        override suspend fun cacheItemDetail(contentId: String, detail: ItemDetail) {
            cachedId = contentId
        }
        override suspend fun getCachedItemDetail(contentId: String): ItemDetail? = preset
    }

    private fun repo(status: HttpStatusCode, body: String, cache: CatalogCachePort): CatalogRepository {
        val client = HttpClient(
            MockEngine { respond(body, status, headersOf(HttpHeaders.ContentType, "application/json")) },
        ) {
            install(ContentNegotiation) { json(SiloJson) }
        }
        return CatalogRepository(CatalogApi(client), cache)
    }

    private fun gatedRepository(
        requestDispatcher: CoroutineDispatcher,
        requestEntered: CompletableDeferred<Unit>,
        releaseResponse: CompletableDeferred<Unit>,
        onRequest: () -> Unit,
    ): CatalogRepository {
        val client = HttpClient(
            MockEngine {
                onRequest()
                requestEntered.complete(Unit)
                releaseResponse.await()
                respond(
                    """{"content_id":"c1","type":"movie","title":"A","cast":[],"crew":[],"subtitles":[],"versions":[]}""",
                    HttpStatusCode.OK,
                    headersOf(HttpHeaders.ContentType, "application/json"),
                )
            },
        ) {
            install(ContentNegotiation) { json(SiloJson) }
        }
        return CatalogRepository(catalogApi = CatalogApi(client), requestDispatcher = requestDispatcher)
    }

    @Test
    fun servesCacheOnServer5xx() = runTest {
        val cache = FakeCache(preset = ItemDetail(contentId = "c1", type = "movie", title = "Cached"))
        val result = repo(HttpStatusCode.BadGateway, "{}", cache).getItemDetail("c1")
        assertTrue(result is ApiResult.Success)
        assertEquals("Cached", result.data.title)
        // A 4xx is the server's answer: never hidden behind the cached copy.
        assertTrue(repo(HttpStatusCode.NotFound, "{}", cache).getItemDetail("c1") is ApiResult.Error)
    }

    /** Spoiler protection decides from the cached copy while the server is out of reach. */
    @Test
    fun readForAnotherScreenUpdatesWhatTheCachedCopySaysWasWatched() = runTest {
        var cached: ItemDetail? = ItemDetail(
            contentId = "c1",
            type = "episode",
            title = "A",
            backdropUrl = "detail-size",
            userData = LeafItemUserData(played = true),
        )
        val cache = object : CatalogCachePort {
            override suspend fun getCachedItemDetail(contentId: String) = cached
            override suspend fun cacheItemDetail(contentId: String, detail: ItemDetail) {
                cached = detail
            }
        }
        val unwatched = """{"content_id":"c1","type":"episode","title":"A","backdrop_url":"screen-size",""" +
            """"user_data":{"played":false},"cast":[],"crew":[],"subtitles":[],"versions":[]}"""

        val read = repo(HttpStatusCode.OK, unwatched, cache).getItemDetail("c1", surface = ArtworkSurface.WATCH_PARTY)

        assertEquals("screen-size", (read as ApiResult.Success).data.backdropUrl)
        assertEquals(false, cached?.userData?.played)
        assertEquals("detail-size", cached?.backdropUrl)

        // Without a copy, this one is better than none.
        cached = null
        repo(HttpStatusCode.OK, unwatched, cache).getItemDetail("c1", surface = ArtworkSurface.WATCH_PARTY)
        assertEquals("screen-size", cached?.backdropUrl)
    }

    @Test
    fun accessChangeReloadDoesNotJoinAnActiveWarmup() = runTest {
        var calls = 0
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val repository = gatedRepository(
            requestDispatcher = StandardTestDispatcher(testScheduler),
            requestEntered = entered,
            releaseResponse = release,
            onRequest = { calls += 1 },
        )

        // The warm-up went out before the access change; the reload after it
        // must send its own request.
        val warmup = async { repository.warmItemDetail("c1") }
        entered.await()
        val reload = async { repository.getItemDetail("c1", joinWarmup = false) }
        repeat(10) { yield() }
        release.complete(Unit)
        listOf(warmup, reload).awaitAll()

        assertEquals(2, calls)
    }

    @Test
    fun cancelingHomePrefetchDoesNotCancelDestinationDetailRequest() = runTest {
        var calls = 0
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val repository = gatedRepository(
            requestDispatcher = StandardTestDispatcher(testScheduler),
            requestEntered = entered,
            releaseResponse = release,
            onRequest = { calls += 1 },
        )

        val homePrefetch = launch { repository.warmItemDetail("c1") }
        entered.await()
        val destination = async { repository.getItemDetail("c1") }
        repeat(10) { yield() }
        homePrefetch.cancelAndJoin()
        release.complete(Unit)

        assertTrue(destination.await() is ApiResult.Success)
        assertEquals(1, calls)
    }

    @Test
    fun detailResponseStartedBeforeProfileSwitchIsNotCachedForNewProfile() = runTest {
        val requestEntered = CompletableDeferred<Unit>()
        val releaseResponse = CompletableDeferred<Unit>()
        val client = HttpClient(
            MockEngine {
                requestEntered.complete(Unit)
                releaseResponse.await()
                respond(
                    """{"content_id":"c1","type":"movie","title":"Profile A","cast":[],"crew":[],"subtitles":[],"versions":[]}""",
                    HttpStatusCode.OK,
                    headersOf(HttpHeaders.ContentType, "application/json"),
                )
            },
        ) {
            install(ContentNegotiation) { json(SiloJson) }
        }
        val cache = FakeCache()
        val identityTransitions = DefaultIdentityTransitionBarrier()
        val repository = CatalogRepository(
            catalogApi = CatalogApi(client),
            catalogCache = cache,
            identityTransitions = identityTransitions,
        )

        val oldProfileRequest = async { repository.getItemDetail("c1") }
        requestEntered.await()
        identityTransitions.changing(IdentityTransitionKind.PROFILE_SWITCH) { }
        releaseResponse.complete(Unit)

        assertTrue(oldProfileRequest.await() is ApiResult.Success)
        assertEquals(null, cache.cachedId)
    }
}
