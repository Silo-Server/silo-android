package org.siloserver.silo.network.apiv2

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.siloserver.silo.model.livetv.TvChannelQuery
import org.siloserver.silo.model.livetv.TvGroupList
import org.siloserver.silo.model.livetv.TvGuideCell
import org.siloserver.silo.model.livetv.TvGuideQuery
import org.siloserver.silo.model.livetv.TvOnNowQuery
import org.siloserver.silo.model.livetv.TvProgramKind
import org.siloserver.silo.model.livetv.TvTune
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeAttributeKey
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.RequireSiloAuthAttributeKey
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.TokenManagerImpl
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The `/api/v2/tv` wire contract as the server's `docs/tv-api.md` and OpenAPI document give it. */
class LiveTvV2Test {
    private var owner: AuthScopeSnapshot? = AuthScopeSnapshot("s", "p", "https://example.invalid", "pin", identityGeneration = 1)
    private val tokens = object : TokenManager by TokenManagerImpl() {
        override suspend fun snapshotCurrentScope() = owner
    }

    /** A start gives up on a slow answer. On a test's own clock, which runs ahead, each answer is slow. */
    private fun onRealTime(test: suspend () -> Unit) = runTest { withContext(Dispatchers.Default) { test() } }

    private fun client(handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData) =
        HttpClient(MockEngine(handler)) { install(ContentNegotiation) { json(SiloJson) } }

    private fun MockRequestHandleScope.json(body: String, status: HttpStatusCode = HttpStatusCode.OK) =
        respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))

    private fun MockRequestHandleScope.problem(status: HttpStatusCode, code: String) = respond(
        """{"type":"https://siloserver.org/docs/api/v2/problems/$code","title":"T","status":${status.value},"detail":"d"}""",
        status,
        headersOf(HttpHeaders.ContentType, "application/problem+json"),
    )

    @Test
    fun capabilityShowsLiveTvOnlyWhenOnAndAllowed() = runTest {
        var body = """{"revision":"r","state":"available","allowed":true,"supported_modes":["scheduled"],"timeshift_window_seconds":0}"""
        val c = client {
            assertEquals("/api/v2/tv/capabilities", it.url.encodedPath)
            assertEquals(owner, it.attributes[AuthScopeAttributeKey])
            assertTrue(it.attributes[RequireSiloAuthAttributeKey])
            json(body)
        }
        try {
            val api = LiveTvV2Api(c, tokens, ApiV2Gate.Unrestricted)
            assertTrue(assertIs<ApiResult.Success<*>>(api.capabilities()).let { (it.data as org.siloserver.silo.model.livetv.TvCapabilities).isAvailable })
            body = """{"revision":"r","state":"available","allowed":false,"supported_modes":["scheduled"],"timeshift_window_seconds":0}"""
            assertFalse((api.capabilities() as ApiResult.Success).data.isAvailable)
            body = """{"revision":"r","state":"disabled","allowed":true,"supported_modes":["scheduled"],"timeshift_window_seconds":0}"""
            assertFalse((api.capabilities() as ApiResult.Success).data.isAvailable)
        } finally {
            c.close()
        }
    }

    @Test
    fun homeRowsReadOnlyTheActingProfilesDisplayLayout() = runTest {
        val c = client {
            assertEquals(owner, it.attributes[AuthScopeAttributeKey])
            assertEquals(HttpMethod.Get, it.method)
            when (it.url.encodedPath) {
                "/api/v2/tv/capabilities" -> json("""{"state":"available","allowed":true,"home_rows":true}""")
                "/api/v2/tv/home-rows" -> {
                    assertNull(it.url.parameters["editing"])
                    json("""{"items":[{"id":"r1","source":"collection","collection_id":"c","item_limit":9,
                        "available":true,"hidden":false,"own":false,"title":"","after":"continue_watching"}]}""")
                }
                else -> error("Unexpected path")
            }
        }
        try {
            val api = LiveTvV2Api(c, tokens, ApiV2Gate.Unrestricted)
            assertTrue((api.capabilities() as ApiResult.Success).data.homeRows)
            val row = (api.homeRows() as ApiResult.Success).data.items.single()
            assertEquals("continue_watching", row.after)
            assertEquals("c", row.collectionId)
            assertEquals(9, row.itemLimit)
        } finally {
            c.close()
        }
    }

    @Test
    fun aGuidePageSendsItsHoursAndPlaceAndReadsEveryKindOfCell() = runTest {
        val seen = mutableListOf<String>()
        val c = client {
            seen += it.url.encodedPath + "?" + it.url.parameters.entries().sortedBy { e -> e.key }.joinToString("&") { e -> "${e.key}=${e.value.single()}" }
            json(
                """{"items":[{"channel":{"id":"ch-1","name":"One","mode":"scheduled","tags":[],"favorite":true,"listed":true},
                "cells":[{"start_at":"2026-01-02T18:00:00.000Z","end_at":"2026-01-02T19:00:00.000Z","status":"program",
                "program":{"id":"prog-1","channel_id":"ch-1","start_at":"2026-01-02T17:30:00.000Z","end_at":"2026-01-02T19:00:00.000Z","title":"T","subtitle":"E","season_number":2,"episode_number":5,"categories":[],"is_live":false,"is_new":false}},
                {"start_at":"2026-01-02T19:00:00.000Z","end_at":"2026-01-02T19:30:00.000Z","status":"block",
                "block":{"start_at":"2026-01-02T19:00:00.000Z","end_at":"2026-01-02T19:40:00.000Z","program_count":12}},
                {"start_at":"2026-01-02T19:30:00.000Z","end_at":"2026-01-02T20:00:00.000Z","status":"program",
                "program":{"id":"prog-2","title":"One","start_at":"2026-01-02T19:30:00.000Z","end_at":"2026-01-02T20:00:00.000Z","listing":"none"}},
                {"start_at":"2026-01-02T20:00:00.000Z","end_at":"2026-01-02T21:00:00.000Z","status":"unavailable","reason":"no_program"}]}],
                "page":{"has_more":true,"next_cursor":"c2"},"position":{"offset":8000,"total":20000,"previous_cursor":"c0"},"search_revision":"s","lineup_revision":"rev","start":"2026-01-02T18:00:00.000Z","end":"2026-01-02T21:00:00.000Z",
                "server_time":"2026-01-02T18:04:05.000Z","timezone":"Europe/Berlin","zz_later_member":1}""",
            )
        }
        try {
            val api = LiveTvV2Api(c, tokens, ApiV2Gate.Unrestricted)
            val page = assertIs<ApiResult.Success<org.siloserver.silo.model.livetv.TvGuidePage>>(
                api.guide(TvGuideQuery(startMs = 1767376800000, endMs = 1767387600000, limit = 50, offset = 8000, collectionId = "col 1", favoritesOnly = true)),
            ).data

            assertEquals(
                "/api/v2/tv/guide?collection_id=col 1&end=2026-01-02T21:00:00.000Z&favorites_only=true&limit=50&offset=8000&start=2026-01-02T18:00:00.000Z",
                seen.single(),
            )
            val row = page.items.single()
            // A channel without a number has none; it is not an empty string.
            assertNull(row.channel.number)
            assertTrue(row.channel.favorite)
            assertEquals(TvGuideCell.STATUS_PROGRAM, row.cells[0].status)
            assertEquals(5, row.cells[0].program?.episodeNumber)
            assertEquals(true, row.cells[0].program?.hasListing)
            assertEquals(12, row.cells[1].block?.programCount)
            assertEquals(false, row.cells[2].program?.hasListing)
            assertEquals(TvGuideCell.STATUS_UNAVAILABLE, row.cells[3].status)
            assertNull(row.cells[3].program)
            assertEquals(8000 to 20000, page.position!!.offset to page.position!!.total)
        } finally {
            c.close()
        }
    }

    private class RecordingDispatcher : CoroutineDispatcher() {
        var dispatches = 0
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            dispatches++
            Dispatchers.Default.dispatch(context, block)
        }
    }

    @Test
    fun guideAndOnNowPagesAreReadAndDecodedOnTheDecodeDispatcher() = runTest {
        val c = client {
            json("""{"items":[],"lineup_revision":"rev","start":"2026-01-02T18:00:00.000Z","end":"2026-01-02T21:00:00.000Z","server_time":"2026-01-02T18:04:05.000Z"}""")
        }
        try {
            val decode = RecordingDispatcher()
            val api = LiveTvV2Api(c, tokens, ApiV2Gate.Unrestricted, decodeDispatcher = decode)
            assertIs<ApiResult.Success<*>>(api.guide(TvGuideQuery(startMs = 1767376800000, endMs = 1767387600000, limit = 40)))
            val afterGuide = decode.dispatches
            assertTrue(afterGuide > 0)
            assertIs<ApiResult.Success<*>>(api.onNow(TvOnNowQuery(40)))
            assertTrue(decode.dispatches > afterGuide)
        } finally {
            c.close()
        }
    }

    @Test
    fun aOneChannelGuideReadSendsNoFilter() = runTest {
        val seen = mutableListOf<String>()
        val c = client {
            seen += it.url.parameters.names().sorted().joinToString(",")
            json(
                """{"items":[],"page":{"has_more":false},"lineup_revision":"rev","start":"2026-01-02T18:00:00.000Z","end":"2026-01-02T21:00:00.000Z",
                "server_time":"2026-01-02T18:04:05.000Z","timezone":"Europe/Berlin","utc_offsets":[{"from":"2026-01-02T18:00:00.000Z","utc_offset_seconds":3600}]}""",
            )
        }
        try {
            val api = LiveTvV2Api(c, tokens, ApiV2Gate.Unrestricted)
            // The server refuses a channel with a filter, so neither is sent beside it.
            val query = TvGuideQuery(startMs = 1767376800000, endMs = 1767387600000, limit = 50, collectionId = "col", favoritesOnly = true,
                channelId = "ch-1", group = "group", search = "word")

            assertIs<ApiResult.Success<org.siloserver.silo.model.livetv.TvGuidePage>>(api.guide(query))
            assertEquals("channel_id,end,limit,start", seen.single())
        } finally {
            c.close()
        }
    }

    @Test
    fun singleChannelOnNowOmitsListFilters() = runTest {
        val c = client {
            assertEquals("/api/v2/tv/on-now", it.url.encodedPath)
            assertEquals(setOf("channel_id", "limit"), it.url.parameters.names())
            assertEquals("ch 1", it.url.parameters["channel_id"])
            assertEquals("1", it.url.parameters["limit"])
            json("""{"items":[],"lineup_revision":"rev","server_time":"2026-01-02T18:04:05.000Z"}""")
        }
        try {
            val api = LiveTvV2Api(c, tokens, ApiV2Gate.Unrestricted)
            val query = TvOnNowQuery(1, collectionId = "col", favoritesOnly = true, search = "word",
                group = "group", channelId = "ch 1")
            assertIs<ApiResult.Success<org.siloserver.silo.model.livetv.TvOnNowPage>>(api.onNow(query))
        } finally {
            c.close()
        }
    }

    @Test
    fun artworkUrlsOfLiveTvAnswersAreResolvedAgainstTheServerWhereverTheyStand() = runTest {
        // A server that signs its own artwork route answers root-relative URLs; one behind object storage answers absolute ones.
        val c = client {
            when (it.url.encodedPath) {
                "/api/v2/tv/on-now" -> json(
                    """{"items":[{"channel":{"id":"ch-1","name":"One","color":"indigo","logo_url":"/api/v2/artwork/tv-channel-images/ch-1/logo/w300.webp?exp=1&sig=a%2Fb"},
                    "now":{"program":{"id":"p","start_at":"2026-01-02T18:00:00.000Z","end_at":"2026-01-02T19:00:00.000Z","title":"T","media_item_id":"m"},
                           "summary":{"media_item_id":"m","type":"movie","title":"T","backdrop_url":"/api/v2/artwork/m/backdrop/w780.webp?exp=1&sig=c","backdrop_thumbhash":"3OcR","poster_url":"https://cdn.example.invalid/p.webp?X-Amz-Signature=d"}}}],
                    "page":{"has_more":false},"lineup_revision":"rev","server_time":"2026-01-02T18:04:05.000Z","timezone":"UTC","utc_offsets":[{"from":"2026-01-02T18:00:00.000Z","utc_offset_seconds":0}]}""",
                )
                "/api/v2/tv/channels" -> json("""{"items":[{"id":"ch-1","name":"One","logo_url":"/api/v2/artwork/tv-channel-images/ch-1/logo/w300.webp?exp=1&sig=a%2Fb"}],"lineup_revision":"rev"}""")
                else -> json(
                    """{"items":[{"channel":{"id":"ch-1","name":"One","logo_url":"/api/v2/artwork/tv-channel-images/ch-1/logo/w300.webp?exp=1&sig=a%2Fb"},"cells":[]}],
                    "page":{"has_more":false},"lineup_revision":"rev","start":"2026-01-02T18:00:00.000Z","end":"2026-01-02T21:00:00.000Z","server_time":"2026-01-02T18:04:05.000Z","timezone":"Europe/Berlin",
                    "utc_offsets":[{"from":"2026-01-02T18:00:00.000Z","utc_offset_seconds":3600}],
                    "summaries":{"m":{"media_item_id":"m","type":"movie","title":"T","backdrop_url":"/api/v2/artwork/m/backdrop/w780.webp?exp=1&sig=c","logo_url":"/api/v2/artwork/m/logo/w500.webp?exp=1&sig=e"}}}""",
                )
            }
        }
        try {
            val api = LiveTvV2Api(c, tokens, ApiV2Gate.Unrestricted)
            // This bare client sends to its default origin; the resolver takes the origin the request went to.
            val origin = "http://localhost"
            val logo = "$origin/api/v2/artwork/tv-channel-images/ch-1/logo/w300.webp?exp=1&sig=a%2Fb"
            val backdrop = "$origin/api/v2/artwork/m/backdrop/w780.webp?exp=1&sig=c"

            val onNow = assertIs<ApiResult.Success<org.siloserver.silo.model.livetv.TvOnNowPage>>(api.onNow(org.siloserver.silo.model.livetv.TvOnNowQuery(limit = 100))).data.items.single()
            // The signed query is carried as sent, not encoded again.
            assertEquals(logo, onNow.channel.logoUrl)
            assertEquals(backdrop, onNow.now?.summary?.backdropUrl)
            // An absolute URL is left alone.
            assertEquals("https://cdn.example.invalid/p.webp?X-Amz-Signature=d", onNow.now?.summary?.posterUrl)

            assertEquals(logo, assertIs<ApiResult.Success<org.siloserver.silo.model.livetv.TvChannelList>>(api.channels(TvChannelQuery(1))).data.items.single().logoUrl)

            val guide = assertIs<ApiResult.Success<org.siloserver.silo.model.livetv.TvGuidePage>>(
                api.guide(TvGuideQuery(startMs = 1767376800000, endMs = 1767387600000, limit = 50, includeSummary = true)),
            ).data
            assertEquals(logo, guide.items.single().channel.logoUrl)
            assertEquals(backdrop, guide.summaries.getValue("m").backdropUrl)
            assertEquals("$origin/api/v2/artwork/m/logo/w500.webp?exp=1&sig=e", guide.summaries.getValue("m").logoUrl)
            assertEquals(3600, guide.utcOffsets.single().utcOffsetSeconds)
        } finally {
            c.close()
        }
    }

    @Test
    fun tuneReadsBothAnswersAndTellsNotFoundDisabledAndAStaleCursorApart() = runTest {
        var answer: suspend MockRequestHandleScope.() -> HttpResponseData = {
            json(
                """{"status":"on_air","mode":"scheduled","server_time":"2026-01-02T18:04:05.000Z","lineup_revision":"rev","file_id":"4217",
                "start_position_seconds":2045.5,"slot_end_at":"2026-01-02T19:00:00.000Z","program":{"id":"prog-1","channel_id":"ch 1","title":"T","start_at":"2026-01-02T17:30:00.000Z","end_at":"2026-01-02T19:00:00.000Z","categories":[],"is_live":false,"is_new":false}}""",
            )
        }
        val c = client {
            assertEquals(HttpMethod.Post, it.method)
            assertEquals("/api/v2/tv/channels/ch%201/tune", it.url.encodedPath)
            answer()
        }
        try {
            val api = LiveTvV2Api(c, tokens, ApiV2Gate.Unrestricted)
            val onAir = assertIs<ApiResult.Success<TvTune>>(api.tune("ch 1")).data
            assertEquals(TvTune.STATUS_ON_AIR, onAir.status)
            assertEquals("4217", onAir.fileId)
            // A server from before the tune named the catalog item.
            assertNull(onAir.mediaItemId)
            answer = { json("""{"status":"on_air","mode":"scheduled","server_time":"2026-01-02T18:04:05.000Z","lineup_revision":"rev","file_id":"4217","media_item_id":"episode:x"}""") }
            assertEquals("episode:x", assertIs<ApiResult.Success<TvTune>>(api.tune("ch 1")).data.mediaItemId)
            assertEquals(2045.5, onAir.startPositionSeconds)

            answer = { json("""{"status":"unavailable","mode":"scheduled","server_time":"2026-01-02T18:04:05.000Z","lineup_revision":"rev","reason":"no_program","retry_after_seconds":300}""") }
            val waiting = assertIs<ApiResult.Success<TvTune>>(api.tune("ch 1")).data
            assertEquals(300, waiting.retryAfterSeconds)
            assertNull(waiting.fileId)

            answer = { problem(HttpStatusCode.NotFound, "not_found") }
            assertTrue(api.tune("ch 1").isTvNotFound())
            answer = { problem(HttpStatusCode.Conflict, "capability_disabled") }
            val off = api.tune("ch 1")
            assertTrue(off.isTvDisabled())
            assertFalse(off.isTvNotFound())
        } finally {
            c.close()
        }
    }

    @Test
    fun favoritesAndHiddenCollectionsAreIdempotentMarksThatExpectNoContent() = runTest {
        val seen = mutableListOf<String>()
        var status = HttpStatusCode.NoContent
        val c = client {
            seen += "${it.method.value} ${it.url.encodedPath}"
            respond("", status)
        }
        try {
            val api = LiveTvV2Api(c, tokens, ApiV2Gate.Unrestricted)
            assertIs<ApiResult.Success<Unit>>(api.setFavorite("ch/1", true))
            assertIs<ApiResult.Success<Unit>>(api.setFavorite("ch/1", false))
            assertIs<ApiResult.Success<Unit>>(api.setCollectionHidden("col", true))
            assertIs<ApiResult.Success<Unit>>(api.setCollectionHidden("col", false))
            assertEquals(
                listOf(
                    "PUT /api/v2/tv/favorites/ch%2F1",
                    "DELETE /api/v2/tv/favorites/ch%2F1",
                    "PUT /api/v2/tv/hidden-collections/col",
                    "DELETE /api/v2/tv/hidden-collections/col",
                ),
                seen,
            )
            // A 200 is not the contract's 204.
            status = HttpStatusCode.OK
            assertFalse(api.setFavorite("ch/1", true) is ApiResult.Success)
        } finally {
            c.close()
        }
    }

    @Test
    fun nothingIsAskedWithoutAnActingProfile() = runTest {
        var sends = 0
        val c = client { sends++; json("{}") }
        try {
            owner = owner!!.copy(profileId = null)
            val api = LiveTvV2Api(c, tokens, ApiV2Gate.Unrestricted)
            assertEquals("identity_changed", assertIs<ApiResult.Error>(api.channels(TvChannelQuery(1))).error)
            assertEquals(0, sends)
        } finally {
            c.close()
        }
    }

    @Test
    fun aStartNobodyWantsAnyMoreIsNotSentAndNotRepeated() = onRealTime {
        // The viewer moves on while the start waits for the capabilities, or once its connection broke.
        for (leavesAt in listOf("/api/v2/playback/capabilities", "/api/v2/tv/channels/ch1/session", null)) {
            var posts = 0
            var wanted = true
            val c = client {
                if (it.url.encodedPath == leavesAt) wanted = false
                if (it.url.encodedPath == "/api/v2/playback/capabilities") {
                    json("""{"installation_id":"device","allowed":true,"state":"available","protocol_versions":[3],"features":[]}""")
                } else if (it.url.encodedPath == "/api/v2/tv/capabilities") {
                    json("{}")
                } else {
                    posts++
                    throw kotlinx.io.IOException("reset")
                }
            }
            try {
                val service = requireNotNull(LiveTvV2Api(c, tokens, ApiV2Gate.Unrestricted).streamClient())
                assertEquals(TvStreamAnswer.NoAnswer, service.start("ch1", "viewer", "attempt", null) { wanted })
                assertEquals(when (leavesAt) { null -> 2; "/api/v2/playback/capabilities" -> 0; else -> 1 }, posts)
            } finally {
                c.close()
            }
        }
    }

    @Test
    fun theInstallationIsReadOnceForAPlayerAndAgainWhenTheServerSaysItChanged() = onRealTime {
        val asked = mutableListOf<String>()
        var installed = "old"
        val c = client {
            if (it.url.encodedPath == "/api/v2/playback/capabilities") {
                asked += "read"
                json("""{"installation_id":"$installed","allowed":true,"state":"available","protocol_versions":[3],"features":[]}""")
            } else if (it.url.encodedPath == "/api/v2/tv/capabilities") {
                json("{}")
            } else {
                val named = Regex("\"installation_id\":\"(\\w+)\"").find(assertIs<TextContent>(it.body).text)!!.groupValues[1]
                asked += named
                if (named == installed) {
                    respond(
                        """{"id":"s1","channel_id":"ch1","state":"ready","heartbeat_interval_seconds":15}""",
                        HttpStatusCode.Created, headersOf(HttpHeaders.ContentType, "application/json"),
                    )
                } else problem(HttpStatusCode.Conflict, "installation_changed")
            }
        }
        try {
            val service = requireNotNull(LiveTvV2Api(c, tokens, ApiV2Gate.Unrestricted).streamClient())
            suspend fun start(attempt: String) = service.start("ch1", "viewer", attempt, null) { true }
            assertIs<TvStreamAnswer.Session>(start("1"))
            assertIs<TvStreamAnswer.Session>(start("2"))
            assertEquals(listOf("read", "old", "old"), asked)

            asked.clear()
            installed = "new"
            assertEquals("installation_changed", assertIs<TvStreamAnswer.Refused>(start("3")).type)
            assertIs<TvStreamAnswer.Session>(start("4"))
            assertEquals(listOf("old", "read", "new"), asked)
        } finally {
            c.close()
        }
    }

    @Test
    fun aQuickStartIsAskedForOnlyWhereItIsOfferedAndDroppedOnceAServerRefusesIt() = onRealTime {
        var capability = """{"live_quick_start":true}"""
        var refuses = false
        var hangs = false
        val asked = mutableListOf<String>()
        val attempts = mutableListOf<String>()
        val session = """{"id":"s","channel_id":"news","state":"starting","heartbeat_interval_seconds":10,"quick_start":true}"""
        val c = client {
            when (it.url.encodedPath) {
                "/api/v2/tv/capabilities" -> if (hangs) awaitCancellation() else json(capability)
                "/api/v2/playback/capabilities" -> json("""{"installation_id":"device","allowed":true,"state":"available","protocol_versions":[3],"features":[]}""")
                else -> {
                    val body = (it.body as? TextContent)?.text
                    val quick = it.url.encodedQuery.ifEmpty { null } ?: body?.let { sent ->
                        val start = SiloJson.parseToJsonElement(sent).jsonObject
                        attempts += start.getValue("attempt_id").toString()
                        start.getValue("client_capabilities").toString()
                    }
                    asked += quick.orEmpty()
                    if (refuses && "quick_start" in quick.orEmpty()) problem(HttpStatusCode.UnprocessableEntity, "validation_failed")
                    else json(session, if (body == null) HttpStatusCode.OK else HttpStatusCode.Created)
                }
            }
        }
        try {
            suspend fun service() = requireNotNull(LiveTvV2Api(c, tokens, ApiV2Gate.Unrestricted).streamClient())
            var service = service()
            assertTrue(assertIs<TvStreamAnswer.Session>(service.start("news", "viewer", "1", null) { true }).session.quickStart)
            service.read("s", waitSeconds = 8)
            service.read("s")
            assertEquals(listOf("""{"quick_start":true}""", "wait_seconds=8", ""), asked)

            // Another server of the cluster is older than the one that offered it.
            asked.clear()
            refuses = true
            assertIs<TvStreamAnswer.Session>(service.start("news", "viewer", "2", null) { true })
            service.start("news", "viewer", "3", null) { true }
            service.read("s", waitSeconds = 8)
            assertEquals(listOf("""{"quick_start":true}""", "{}", "{}", ""), asked)
            assertEquals(attempts, attempts.distinct(), "The server repeats a refusal to the attempt it refused")

            asked.clear()
            capability = "{}"
            service = service()
            service.start("news", "viewer", "4", null) { true }
            service.read("s", waitSeconds = 8)
            assertEquals(listOf("{}", ""), asked)

            // The answer never comes: the channel starts without it.
            asked.clear()
            hangs = true
            service = service()
            assertIs<TvStreamAnswer.Session>(service.start("news", "viewer", "5", null) { true })
            assertEquals(listOf("{}"), asked)
        } finally {
            c.close()
        }
    }

    @Test
    fun onlyAnExplicitLiveHevcFlagEnablesTheNewStartMembers() = onRealTime {
        var capability = "{}"
        var asked = 0
        val bodies = mutableListOf<String>()
        val c = client {
            when (it.url.encodedPath) {
                "/api/v2/tv/capabilities" -> json(capability).also { asked++ }
                "/api/v2/playback/capabilities" -> json("""{"installation_id":"device","allowed":true,"state":"available","protocol_versions":[3],"features":[]}""")
                else -> {
                    bodies += assertIs<TextContent>(it.body).text
                    problem(HttpStatusCode.Forbidden, "playback_not_allowed")
                }
            }
        }
        try {
            var service = requireNotNull(LiveTvV2Api(c, tokens, ApiV2Gate.Unrestricted).streamClient())
            assertFalse(service.takesHevc())
            service.start("news", "viewer", "1", null) { true }
            assertEquals(SiloJson.parseToJsonElement("{}"), SiloJson.parseToJsonElement(bodies.single()).jsonObject["client_capabilities"])
            capability = """{"live_hevc":true}"""
            service = requireNotNull(LiveTvV2Api(c, tokens, ApiV2Gate.Unrestricted).streamClient())
            repeat(2) { assertTrue(service.takesHevc()) }
            assertEquals(2, asked, "A change of channel does not ask again")
            service.start("news", "viewer", "2", "old", TvHevc(1920, 1080, listOf("hlg"), 2_000_000)) { true }
            val expected = SiloJson.parseToJsonElement(
                """{"video_codecs":["hevc"],"max_width":1920,"max_height":1080,"dynamic_ranges":["hlg"],"max_bitrate":2000000}""",
            )
            val start = SiloJson.parseToJsonElement(bodies.last()).jsonObject
            assertEquals(expected, start["client_capabilities"])
            assertEquals(JsonPrimitive("old"), start["replace_session_id"])
        } finally {
            c.close()
        }
    }

    @Test
    fun liveStreamUsesOneProfileAndOnlyAcceptsDeliveryFromItsServer() = onRealTime {
        val requests = mutableListOf<String>()
        val session = """{"id":"s1","channel_id":"ch1","state":"ready","heartbeat_interval_seconds":15,"master_url":"/api/v2/tv/live/s/test/master.m3u8"}"""
        val c = client {
            requests += it.method.value + " " + it.url.encodedPath
            assertEquals(owner, it.attributes[AuthScopeAttributeKey])
            when (it.url.encodedPath) {
                "/api/v2/playback/capabilities" -> json("""{"installation_id":"device","allowed":true,"state":"available","protocol_versions":[3],"features":[]}""")
                "/api/v2/tv/channels/ch1/session" -> {
                    // Without a figure of its own the app gets all the rewind the server gives this profile.
                    assertFalse("max_timeshift_window_seconds" in assertIs<TextContent>(it.body).text)
                    respond(session, HttpStatusCode.Created, headersOf(HttpHeaders.ContentType, "application/json"))
                }
                "/api/v2/tv/sessions/s1/heartbeat" -> json(session)
                "/api/v2/tv/capabilities" -> json("{}")
                else -> error("Unexpected request")
            }
        }
        try {
            val service = requireNotNull(LiveTvV2Api(c, tokens, ApiV2Gate.Unrestricted).streamClient())
            val started = assertIs<TvStreamAnswer.Session>(service.start("ch1", "viewer", "attempt", null) { true })
            assertEquals("https://example.invalid:443/api/v2/tv/live/s/test/master.m3u8", service.playlist(started.session))
            assertNull(service.playlist(TvStreamSession("s1", "ch1", "ready", 10, masterUrl = "https://other.invalid/master.m3u8")))
            assertIs<TvStreamAnswer.Session>(service.heartbeat("s1", paused = true))
            owner = owner?.copy(profileId = "other")
            assertEquals("identity_changed", assertIs<ApiResult.Error>(service.stop("s1")).error)
            // The playback capabilities, the Live TV capabilities, the start and the heartbeat.
            assertEquals(4, requests.size)
        } finally {
            c.close()
        }
    }

    @Test
    fun stallsAreToldOnlyToAServerThatTakesThem() = runTest {
        var capabilities: String? = null
        var asked = 0
        val beats = mutableListOf<String>()
        val c = client {
            if (it.url.encodedPath == "/api/v2/tv/capabilities") {
                asked++
                capabilities?.let { body -> json(body) } ?: throw kotlinx.io.IOException("reset")
            } else {
                beats += assertIs<TextContent>(it.body).text
                json("""{"id":"s1","channel_id":"ch1","state":"ready","heartbeat_interval_seconds":15}""")
            }
        }
        try {
            val service = requireNotNull(LiveTvV2Api(c, tokens, ApiV2Gate.Unrestricted).streamClient())
            // On a real clock: the test's own would run past the limit for the capability at once.
            suspend fun beat(id: String): String = withContext(Dispatchers.Default) {
                assertIs<TvStreamAnswer.Session>(service.heartbeat(id, paused = false, TvStreamStalls(2, 5_250)))
                beats.last()
            }
            assertEquals("""{"is_paused":false}""", beat("s1"))
            capabilities = """{"state":"available","allowed":true,"supported_modes":["live"]}"""
            assertEquals("""{"is_paused":false}""", beat("s1"))
            // Asked again for the next session: the server may be a newer one by then.
            capabilities = """{"state":"available","allowed":true,"supported_modes":["live"],"live_stall_reports":true}"""
            assertEquals("""{"is_paused":false}""", beat("s1"))
            assertEquals("""{"is_paused":false,"stall_count":2,"stalled_ms":5250}""", beat("s2"))
            beat("s2")
            assertEquals(3, asked)
        } finally {
            c.close()
        }
    }

    @Test
    fun aRefusedLiveStartKeepsItsReasonAndItsWait() = onRealTime {
        var refusal = """{"type":"https://example.invalid/problems/tv_stream_limit_reached","title":"t","status":409,"detail":"for logs","errors":[{"location":"body","code":"conversion_limit"}]}"""
        val c = client {
            when (it.url.encodedPath) {
                "/api/v2/playback/capabilities" -> json("""{"installation_id":"device","allowed":true,"state":"available","protocol_versions":[3],"features":[]}""")
                "/api/v2/tv/sessions/s1" -> json("""{"id":"s1","channel_id":"ch1","state":"ended","heartbeat_interval_seconds":15,"end_reason":"stopped_by_admin"}""")
                else -> respond(refusal, HttpStatusCode.Conflict, headersOf(HttpHeaders.RetryAfter, "20"))
            }
        }
        try {
            val service = requireNotNull(LiveTvV2Api(c, tokens, ApiV2Gate.Unrestricted).streamClient())
            assertEquals(
                TvStreamAnswer.Refused(409, "tv_stream_limit_reached", "conversion_limit", 20),
                service.start("ch1", "viewer", "attempt", null) { true },
            )
            // A proxy's page in place of a problem still refuses.
            refusal = "<html>"
            assertEquals(TvStreamAnswer.Refused(409, "", null, 20), service.start("ch1", "viewer", "attempt", null) { true })
            assertEquals("stopped_by_admin", assertIs<TvStreamAnswer.Session>(service.read("s1")).session.endReason)
        } finally {
            c.close()
        }
    }

    @Test
    fun stopRetriesTransientFailureOnceAndRequiresAcknowledgment() = runTest {
        var deletes = 0
        val c = client {
            assertEquals(HttpMethod.Delete, it.method)
            assertEquals("/api/v2/tv/sessions/s1", it.url.encodedPath)
            assertEquals(owner, it.attributes[AuthScopeAttributeKey])
            if (++deletes < 4) problem(HttpStatusCode.ServiceUnavailable, "unavailable")
            else respond("", HttpStatusCode.NoContent)
        }
        try {
            val service = requireNotNull(LiveTvV2Api(c, tokens, ApiV2Gate.Unrestricted).streamClient())
            assertIs<ApiResult.Error>(service.stop("s1"))
            assertEquals(2, deletes)
            assertIs<ApiResult.Success<*>>(service.stop("s1"))
            assertEquals(4, deletes)
        } finally {
            c.close()
        }
    }

    @Test
    fun groupsAlreadyReadStandWhenALaterPageFailsUnlessTheyAreNoLongerTheProfiles() = runTest {
        suspend fun groups(status: HttpStatusCode, code: String): Pair<ApiResult<TvGroupList>, Int> {
            var reads = 0
            val c = client {
                reads++
                if (it.url.parameters["cursor"] != null) problem(status, code)
                else json("""{"items":[{"name":"News"}],"page":{"has_more":true,"next_cursor":"next"},"lineup_revision":"r"}""")
            }
            return try {
                LiveTvV2Api(c, tokens, ApiV2Gate.Unrestricted).groups() to reads
            } finally {
                c.close()
            }
        }

        val (failed, _) = groups(HttpStatusCode.InternalServerError, "internal")
        val kept = (failed as ApiResult.Success).data
        assertEquals(listOf("News"), kept.items.map { it.name })
        assertTrue(kept.cutShort)

        // A lineup that never holds still is asked about three times.
        val (moving, reads) = groups(HttpStatusCode.BadRequest, "invalid_cursor")
        assertEquals(listOf("News"), (moving as ApiResult.Success).data.items.map { it.name })
        assertEquals(6, reads)

        val (off, _) = groups(HttpStatusCode.Conflict, "capability_disabled")
        assertTrue(off.isTvDisabled())
    }

    @Test
    fun everyPageOfGroupsIsReadAndALineupThatChangesMeanwhileStartsTheReadOver() = runTest {
        val cursors = mutableListOf<String?>()
        val c = client {
            assertEquals("/api/v2/tv/groups", it.url.encodedPath)
            val cursor = it.url.parameters["cursor"].also(cursors::add)
            when {
                cursors.size == 2 -> problem(HttpStatusCode.BadRequest, "invalid_cursor")
                cursor == null -> json("""{"items":[{"name":"News"}],"page":{"has_more":true,"next_cursor":"c${cursors.size}"},"lineup_revision":"r"}""")
                else -> json("""{"items":[{"name":"Sports"}],"page":{"has_more":false},"lineup_revision":"r"}""")
            }
        }
        try {
            val groups = LiveTvV2Api(c, tokens, ApiV2Gate.Unrestricted).groups()
            assertEquals(listOf("News", "Sports"), (groups as ApiResult.Success).data.items.map { it.name })
            assertEquals(listOf(null, "c1", null, "c3"), cursors)
        } finally {
            c.close()
        }
    }

    @Test
    fun aChannelPageOpensAtAChannelOrAPlaceAndSaysWhatTheSearchFound() = runTest {
        val asked = mutableListOf<String>()
        val c = client {
            asked += it.url.encodedQuery
            when (it.url.encodedPath) {
                "/api/v2/tv/groups" -> json("""{"items":[{"name":"News","channel_count":231}],"page":{"has_more":false},"lineup_revision":"r"}""")
                "/api/v2/tv/collections" -> json("""{"items":[{"id":"c","name":"Linked","channel_ids":[],"channel_count":4210}],"lineup_revision":"r"}""")
                else -> json("""{"items":[{"id":"1","name":"One","mode":"live","group":"News","logo_tone":"dark","unplayable":"unsupported",
                    "matched":{"by":"upcoming","program_title":"Final","program_id":"p","program_start_at":"2026-01-02T20:00:00.000Z","program_end_at":"2026-01-02T22:00:00.000Z"}},
                    {"id":"2","name":"Two","unplayable":"later_reason"}],"lineup_revision":"r","position":{"offset":40,"total":90}}""")
            }
        }
        try {
            val api = LiveTvV2Api(c, tokens, ApiV2Gate.Unrestricted)
            val page = (api.channels(TvChannelQuery(40, around = "1")) as ApiResult.Success).data
            api.channels(TvChannelQuery(40, offset = 80))
            assertEquals(listOf("limit=40&around=1", "limit=40&offset=80"), asked)
            assertEquals(90, page.position?.total)
            val (first, second) = page.items
            assertEquals("News" to "dark", first.group to first.logoTone)
            assertTrue(first.cannotPlay)
            // A reason from a newer server says nothing to this app.
            assertFalse(second.cannotPlay)
            assertEquals("Final", first.matched?.programTitle)
            assertEquals(231, (api.groups() as ApiResult.Success).data.items.single().channelCount)
            assertEquals(4210, (api.collections(false) as ApiResult.Success).data.items.single().channelCount)
        } finally {
            c.close()
        }
    }

    @Test
    fun onNowIsNarrowedToOneTypeOfProgramAndListsWhatFollows() = runTest {
        val seen = mutableListOf<String>()
        val c = client {
            seen += it.url.parameters.entries().sortedBy { e -> e.key }.joinToString("&") { e -> "${e.key}=${e.value.single()}" }
            json(
                """{"items":[{"channel":{"id":"1","name":"One"},"now":{"program":{"id":"a","kind":"news"}},
                "upcoming":[{"program":{"id":"b","kind":"later_kind"}},{"program":{"id":"c"}}]}],"lineup_revision":"rev"}""",
            )
        }
        try {
            val api = LiveTvV2Api(c, tokens, ApiV2Gate.Unrestricted)
            suspend fun read(query: TvOnNowQuery) = (api.onNow(query) as ApiResult.Success).data.items.single()
            val item = read(TvOnNowQuery(40, programKind = TvProgramKind.News))
            assertEquals(TvProgramKind.News, item.now?.program?.programKind)
            // A type this app does not know, and none at all.
            assertEquals(listOf(null, null), item.upcoming?.map { it.program.programKind })
            read(TvOnNowQuery(1, channelId = "1", upcoming = 5, programKind = TvProgramKind.News))
            assertEquals(listOf("limit=40&program_kind=news", "channel_id=1&limit=1&upcoming=5"), seen)
        } finally {
            c.close()
        }
    }

    @Test
    fun aProgramReadByItselfSaysWhoIsInItAndAnOlderServerLeavesThatOut() = runTest {
        val asked = mutableListOf<String>()
        val c = client {
            asked += it.url.encodedQuery
            if (it.url.encodedPath.endsWith("/old")) json("""{"id":"old","title":"Old","description":"A plot."}""") else json(
                """{"id":"new","title":"New","star_rating":"7.5/10","air_date":"2008-01-20","is_repeat":true,
                "credits":[{"role":"actor","name":"Ann Actor","character":"Captain Rowe"},{"role":"later_role","name":"Someone"}],
                "summary":{"media_item_id":"m","type":"episode","title":"Pilot","genres":["Drama"],"runtime":52}}""",
            )
        }
        try {
            val api = LiveTvV2Api(c, tokens, ApiV2Gate.Unrestricted)
            val full = (api.program("new", backdropWidth = 640) as ApiResult.Success).data
            assertEquals("7.5/10" to "2008-01-20", full.starRating to full.airDate)
            assertEquals("Captain Rowe", full.credits.first().character)
            assertTrue(full.isRepeat)
            assertEquals(52, full.summary?.runtime)
            val old = (api.program("old") as ApiResult.Success).data
            assertEquals("A plot.", old.description)
            assertTrue(old.credits.isEmpty())
            assertNull(old.summary)
            assertEquals(listOf("backdrop_width=640", ""), asked)
        } finally {
            c.close()
        }
    }
}
