package org.siloserver.silo.tv.ui.screens.watchparty

import android.app.Application
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.test.junit4.createComposeRule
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
import org.junit.Rule
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.common.watchparty.WatchPartyPreviews
import org.siloserver.silo.model.catalog.ItemDetail
import org.siloserver.silo.network.AccessChangeSignals
import org.siloserver.silo.network.DefaultIdentityTransitionBarrier
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.api.CatalogApi
import org.siloserver.silo.repository.CatalogRepository
import org.siloserver.silo.repository.port.CatalogCachePort
import java.io.IOException
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A guest waits in the lobby on a title their profile may not open. When a
 * manager allows it, the lobby must offer it without being opened again, and
 * only the server's answer may do that, never the TV's cached copy.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TvStagedTitleAccessTest {
    @get:Rule
    val composeRule = createComposeRule()

    private enum class Server { Refuses, Unreachable, Allows }

    private var server = Server.Refuses
    private var requests = 0
    private var now = 0L
    private val signals = AccessChangeSignals(nowMillis = { now })
    private val client = HttpClient(
        MockEngine(
            MockEngineConfig().apply {
                dispatcher = Dispatchers.Unconfined
                addHandler {
                    requests++
                    when (server) {
                        Server.Refuses -> respond(
                            """{"type":"about:blank","title":"not_found","status":404,"detail":"Item not found"}""",
                            HttpStatusCode.NotFound,
                            headersOf(HttpHeaders.ContentType, "application/problem+json"),
                        )
                        Server.Unreachable -> throw IOException("offline")
                        Server.Allows -> respond(
                            """{"content_id":"$TITLE","type":"movie","title":"From the server","cast":[],"crew":[],"versions":[],"subtitles":[]}""",
                            HttpStatusCode.OK,
                            headersOf(HttpHeaders.ContentType, "application/json"),
                        )
                    }
                }
            },
        ),
    ) { install(ContentNegotiation) { json(SiloJson) } }

    @AfterTest
    fun tearDown() {
        stopKoin()
        client.close()
    }

    @Test
    fun `a title allowed while the lobby is open comes back, from the server only`() {
        startKoin { modules(module { single { signals } }) }
        val catalog = CatalogRepository(
            CatalogApi(client),
            catalogCache = object : CatalogCachePort {
                override suspend fun getCachedItemDetail(contentId: String) =
                    ItemDetail(contentId = contentId, type = "movie", title = "From the cache")
            },
        )
        val previews = WatchPartyPreviews(DefaultIdentityTransitionBarrier())
        val shown = mutableListOf<String>()
        composeRule.setContent {
            val staged = rememberTvStagedPreview(TITLE, fileId = null, libraryId = null, suggestions = emptyList(), catalog = catalog, previews = previews)
            SideEffect {
                val title = if (staged?.unavailable == true) "refused" else staged?.title.orEmpty()
                if (shown.lastOrNull() != title) shown += title
            }
        }
        composeRule.waitUntil { shown.lastOrNull() == "refused" }
        val opening = shown.toList()

        accessChanges(Server.Unreachable)
        assertEquals(opening, shown)

        accessChanges(Server.Allows)
        composeRule.waitUntil { shown.last() == "From the server" }
        assertEquals(opening + "From the server", shown)
    }

    /** The server reports an access change, and answers the next read as [answer]. */
    private fun accessChanges(answer: Server) {
        val before = requests
        server = answer
        // Far enough apart to count as separate changes.
        now += 2 * AccessChangeSignals.ACCESS_CHANGE_COALESCE_MS
        signals.reportAccessChanged()
        composeRule.waitUntil("the lobby reads the title again") { requests > before }
        composeRule.waitForIdle()
    }

    private companion object {
        const val TITLE = "movie-1"
    }
}
