package org.siloserver.silo.common.data.sync

import io.ktor.util.date.GMTDate
import java.time.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.siloserver.silo.repository.port.EbookTurn
import org.siloserver.silo.network.apiv2.ApiV2Gate

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.siloserver.silo.common.data.db.SiloDatabase
import org.siloserver.silo.common.data.repository.RoomUserItemStateRepository
import org.siloserver.silo.network.*
import org.siloserver.silo.network.api.*
import org.siloserver.silo.network.apiv2.EbookReaderV2Api
import kotlin.test.*

@RunWith(RobolectricTestRunner::class)
class OrderedEbookProgressTest {
    private val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), SiloDatabase::class.java)
        .allowMainThreadQueries().build()
    private val barrier = DefaultIdentityTransitionBarrier()
    private val scope = AuthScopeSnapshot("server", "profile", "https://example.invalid", "proof", isIdentityGenerationStamped = true)
    private var login = "login-1"
    private var temporary = false
    private val tokens = object : TokenManager by TokenManagerImpl(), DurableLoginAuthorityProvider {
        override suspend fun snapshotCurrentScope() = scope
        override suspend fun snapshotDurableLoginAuthority() = if (temporary) null else DurableLoginAuthority(login, scope)
    }
    @AfterTest fun close() { db.close(); server.close() }
    private fun recorder() = RoomUserItemStateRepository(db, { scope }, ebookAuthorities = tokens, identityTransitions = barrier)

    @Test fun eventTimeSurvivesRetryAndBackwardMoveDoesNotUseLegacyGetGuard() = runTest {
        val bodies = mutableListOf<String>(); var fail = true
        val c = HttpClient(MockEngine { request ->
            // It asks for the server's time first, which this one doesn't tell.
            if (request.url.encodedPath == "/api/v2/progress") return@MockEngine respondError(HttpStatusCode.NotFound)
            assertEquals(HttpMethod.Put, request.method)
            bodies += request.body.toByteArray().decodeToString()
            respond(if (fail) "{}" else """{"progress":{"content_id":"book","file_id":"7","location":"back","progress":0.2,"updated_at":"1970-01-01T00:00:01Z"}}""",
                if (fail) HttpStatusCode.ServiceUnavailable else HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }) { install(ContentNegotiation) { json(SiloJson) } }
        try {
            val authority = requireNotNull(tokens.snapshotDurableLoginAuthority())
            recorder().recordEbookProgress(authority, "book", EbookTurn(7, "back", 0.2, DeviceMoment(1000)))
            var now = 2000L
            val engine = SyncEngine(db, PersonalDataApi(c), EbookReaderApi(EbookReaderV2Api(c, tokens, ApiV2Gate.Unrestricted)), { scope },
                now = { now }, ebookAuthorities = tokens)
            assertEquals(1, engine.drainOnce().retriable)
            fail = false; now = 100_000
            assertEquals(1, engine.drainOnce().synced)
            assertEquals(2, bodies.size); assertEquals(bodies.first(), bodies.last())
            assertTrue(bodies.first().contains("1970-01-01T00:00:01Z"))
        } finally { c.close() }
    }

    @Test fun temporaryOverlayPausesAndReplacementLoginQuarantinesWithoutSending() = runTest {
        var sends = 0
        val c = HttpClient(MockEngine { sends++; respond("{}") })
        try {
            recorder().recordEbookProgress(requireNotNull(tokens.snapshotDurableLoginAuthority()), "book", EbookTurn(7, "page", 0.2, DeviceMoment(1000)))
            val id = db.dirtyOperationDao().dueBatch("server", "", "profile", 2000, 10).single().id
            val engine = SyncEngine(db, PersonalDataApi(c), EbookReaderApi(EbookReaderV2Api(c, tokens, ApiV2Gate.Unrestricted)), { scope }, now = { 2000 }, ebookAuthorities = tokens)
            temporary = true
            engine.drainOnce()
            assertEquals("pending", db.dirtyOperationDao().getById(id)?.state)
            temporary = false; login = "replacement"
            engine.drainOnce()
            assertEquals("ebook_identity_quarantined", db.dirtyOperationDao().getById(id)?.state)
            assertEquals(0, sends)
        } finally { c.close() }
    }

    // Time passes for the server and since the device booted alike; the device's clock can be off, and be corrected.
    private var passedMs = 0L
    private var deviceIsAheadMs = 0L
    private val serverNowMs get() = NOON + passedMs
    private val deviceClock = DeviceClock { DeviceMoment(serverNowMs + deviceIsAheadMs, 5_000_000 + passedMs, boot = 3) }

    /** The place the server has, and when it was saved. */
    private var onServer: Pair<String, Long>? = null

    /** Keeps the newest place by its time and refuses one from the future, as the server does. */
    private val server = HttpClient(MockEngine { request ->
        val body = when {
            request.url.encodedPath == "/api/v2/progress" -> """{"items":[],"page":{"has_more":false}}"""
            request.method == HttpMethod.Get -> placeJson()
            else -> {
                val sent = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                val at = Instant.parse(sent.getValue("updated_at").jsonPrimitive.content).toEpochMilli()
                if (at > serverNowMs) return@MockEngine respondError(HttpStatusCode.BadRequest)
                if (at > (onServer?.second ?: 0)) onServer = sent.getValue("location").jsonPrimitive.content to at
                placeJson()
            }
        }
        respond(body, HttpStatusCode.OK, headersOf(
            HttpHeaders.ContentType to listOf("application/json"),
            HttpHeaders.Date to listOf(GMTDate(serverNowMs).toHttpDate()),
        ))
    }) { install(ContentNegotiation) { json(SiloJson) } }
    private val serverClock = ServerClock(deviceClock)
    private val ebooks = EbookReaderV2Api(server, tokens, ApiV2Gate.Unrestricted, serverClock)
    private val recorder = RoomUserItemStateRepository(db, { scope }, now = { deviceClock.now().wallMs }, ebookAuthorities = tokens,
        identityTransitions = barrier, serverClock = serverClock)

    private fun placeJson() = onServer?.let { (location, at) ->
        """{"progress":{"content_id":"book","file_id":"7","location":"$location","progress":0.4,"updated_at":"${Instant.ofEpochMilli(at)}"}}"""
    } ?: "{}"

    /** Turns to a page now, or [at] a moment before that is only now recorded. */
    private suspend fun turnTo(location: String, at: DeviceMoment = deviceClock.now(), fileId: Int = 7) =
        recorder.recordEbookProgress(requireNotNull(tokens.snapshotDurableLoginAuthority()), "book", EbookTurn(fileId, location, 0.5, at))

    /** Opens the ebook online: where it is then. */
    private suspend fun placeAfterAsking(): String? {
        val here = recorder.ebookPlaces("book")
        val answer = ebooks.progress("book", scope) as ApiResult.Success
        return recorder.ebookPlaceAnswered("book", here.waiting, answer.data).last?.location
    }

    private suspend fun placeOffline(): String? = recorder.ebookPlaces("book").last?.location

    private suspend fun send() {
        val personal = PersonalDataApi(server, tokenManager = tokens, serverClock = serverClock)
        SyncEngine(db, personal, EbookReaderApi(ebooks), { scope }, now = { deviceClock.now().wallMs }, ebookAuthorities = tokens, serverClock = serverClock)
            .drainOnce()
    }

    /** Read on at noon, on a phone ten minutes slow, from where another device was five minutes ago. */
    @Test fun aSlowClockDoesNotMakeAPageLookOlderThanThePlaceItFollows() = runTest {
        deviceIsAheadMs = -10 * MINUTE
        onServer = "page:40" to serverNowMs - 5 * MINUTE
        assertEquals("page:40", placeAfterAsking())
        assertEquals("page:40", placeOffline())

        passedMs += MINUTE
        turnTo("page:80")
        assertEquals("page:80", placeAfterAsking())
        send()
        assertEquals("page:80", onServer?.first)
        assertEquals("page:80", placeAfterAsking())
    }

    @Test fun aClockSetBackBetweenTwoPagesKeepsTheirOrderAndTheServersToo() = runTest {
        deviceIsAheadMs = 5 * MINUTE
        turnTo("page:10")
        turnTo("page:20", fileId = 8)
        deviceIsAheadMs = 0
        passedMs += MINUTE
        turnTo("page:80")

        assertEquals("page:80", placeOffline())
        send()
        assertEquals("page:80", onServer?.first)
        assertEquals("page:80", placeAfterAsking())
    }

    @Test fun ofTwoPagesInOneMillisecondTheLastCounts() = runTest {
        turnTo("page:1", fileId = 8)
        turnTo("page:2")

        assertEquals("page:2", placeOffline())
        send()
        assertEquals("page:2", onServer?.first)
    }

    @Test fun aPageThatArrivesLateReplacesNothingNewer() = runTest {
        deviceIsAheadMs = -10 * MINUTE
        onServer = "page:40" to serverNowMs - 5 * MINUTE
        placeAfterAsking()
        val before = deviceClock.now()
        passedMs += 1_000
        turnTo("page:80")
        turnTo("page:20", at = before)
        turnTo("other-file", at = before, fileId = 8)

        assertEquals(setOf(7), recorder.ebookPlaces("book").byFile.keys)
        assertEquals("page:80", placeOffline())
        send()
        assertEquals("page:80", onServer?.first)
    }

    /** Also when the clock was fast at the time and has been corrected: the page is as old as it is. */
    @Test fun aPageStandsBehindOneAnotherDeviceTurnedToLater() = runTest {
        deviceIsAheadMs = 5 * MINUTE
        turnTo("page:20")
        val late = deviceClock.now()
        deviceIsAheadMs = 0
        passedMs += MINUTE
        onServer = "page:60" to serverNowMs
        passedMs += MINUTE

        send()
        assertEquals("page:60", onServer?.first)
        assertEquals("page:60", placeAfterAsking())
        // One turned to before the server answered, and recorded after.
        turnTo("page:21", at = late)
        assertEquals("page:60", placeOffline())
        send()
        assertEquals("page:60", onServer?.first)
    }

    private companion object {
        const val MINUTE = 60_000L
        val NOON = Instant.parse("2026-01-01T12:00:00Z").toEpochMilli()
    }
}
