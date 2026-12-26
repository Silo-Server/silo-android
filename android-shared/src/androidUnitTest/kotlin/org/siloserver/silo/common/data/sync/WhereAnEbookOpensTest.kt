package org.siloserver.silo.common.data.sync

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.siloserver.silo.common.data.db.SiloDatabase
import org.siloserver.silo.common.data.repository.RoomUserItemStateRepository
import org.siloserver.silo.model.book.MarkedBook
import org.siloserver.silo.network.*
import org.siloserver.silo.network.api.*
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.network.apiv2.EbookReaderV2Api
import org.siloserver.silo.repository.EbookPlaces
import org.siloserver.silo.repository.EbookReaderRepository
import org.siloserver.silo.repository.port.PersonalWrite
import java.time.Instant
import kotlin.test.*

/** What waits is sent, then the server's answer counts. Only what could not be sent counts from this device. */
@RunWith(RobolectricTestRunner::class)
class WhereAnEbookOpensTest {
    private val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), SiloDatabase::class.java)
        .allowMainThreadQueries().build()
    private val scope = AuthScopeSnapshot("server", "profile", "https://example.invalid", "proof", isIdentityGenerationStamped = true)
    private val authority = DurableLoginAuthority("login", scope)
    private val tokens = object : TokenManager by TokenManagerImpl(), DurableLoginAuthorityProvider {
        override suspend fun snapshotCurrentScope() = scope
        override suspend fun snapshotDurableLoginAuthority() = authority
    }
    private val device = RoomUserItemStateRepository(db, { scope }, now = { nowMs }, ebookAuthorities = tokens,
        identityTransitions = DefaultIdentityTransitionBarrier())

    /** The server keeps the page with the newest time, and refuses one from the future. */
    private var saved: Saved? = null
    private var nowMs = 100_000L
    private var answersSaves: suspend () -> Boolean = { true }
    private var answersReads: suspend () -> Boolean = { true }
    private data class Saved(val fileId: String, val location: String, val atMs: Long)

    private val http = HttpClient(MockEngine { request ->
        val read = request.method == HttpMethod.Get
        // What the answer says is what the server knew when it was asked.
        val answer = saved
        if (!(if (read) answersReads() else answersSaves())) return@MockEngine respondError(HttpStatusCode.ServiceUnavailable)
        if (read) return@MockEngine respondPlace(answer)
        val sent = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject.mapValues { it.value.jsonPrimitive.content }
        val atMs = Instant.parse(sent.getValue("updated_at")).toEpochMilli()
        if (atMs > nowMs) return@MockEngine respond(FROM_THE_FUTURE, HttpStatusCode.UnprocessableEntity, headersOf(HttpHeaders.ContentType, "application/problem+json"))
        if (atMs > (saved?.atMs ?: 0)) saved = Saved(sent.getValue("file_id"), sent.getValue("location"), atMs)
        respondPlace(saved)
    }) { install(ContentNegotiation) { json(SiloJson) } }

    private fun MockRequestHandleScope.respondPlace(place: Saved?) = respond(
        place?.run { """{"progress":{"content_id":"ebook","file_id":"$fileId","location":"$location","progress":0.4,"updated_at":"${Instant.ofEpochMilli(atMs)}"}}""" } ?: "{}",
        HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"),
    )

    private val api = EbookReaderV2Api(http, tokens, ApiV2Gate.Unrestricted)
    private val engine = SyncEngine(db, PersonalDataApi(http), EbookReaderApi(api), { scope }, now = { nowMs }, ebookAuthorities = tokens)

    private val sends = CoroutineScope(Dispatchers.IO)

    @AfterTest fun close() { sends.cancel(); db.close(); http.close() }

    private suspend fun turnTo(location: String, atMs: Long = nowMs) = device.recordEbookProgress(authority, "ebook", 7, location, 0.2, atMs)

    /** Whose place the ebook opens on, and which. */
    private suspend fun opensOn(sendAtMostMs: Long = 10_000): Pair<String, String?> {
        val sender = WaitingEbookSender(db, { scope }, { engine.drainOnce() }, { true }, sends, sendAtMostMs, { nowMs })
        val last = assertNotNull(EbookPlaces(device, EbookReaderRepository(EbookReaderApi(api), api), { scope }, sender::send).last("ebook"))
        return (if (last.byServer) "server" else "device") to last.place?.location
    }

    @Test fun nothingWaits() = runBlocking<Unit> {
        turnTo("here", atMs = 1_000)
        engine.drainOnce()
        saved = Saved("8", "elsewhere", 2_000)
        assertEquals("server" to "elsewhere", opensOn())
    }

    @Test fun aWaitingPageIsSentFirstAndTheServerDecides() = runBlocking<Unit> {
        saved = Saved("8", "elsewhere", 1_000)
        turnTo("here", atMs = 2_000)
        assertEquals("server" to "here", opensOn())

        turnTo("here later", atMs = 3_000)
        saved = Saved("8", "elsewhere later", 4_000)
        assertEquals("server" to "elsewhere later", opensOn())
    }

    @Test fun aWaitingPageThatCannotBeSentCounts() = runBlocking<Unit> {
        saved = Saved("8", "elsewhere", 1_000)
        turnTo("here", atMs = 2_000)
        answersSaves = { false }
        assertEquals("device" to "here", opensOn())
        // Opening it again tries again, however long the outbox would have waited after that.
        answersSaves = { true }
        assertEquals("server" to "here", opensOn())

        turnTo("here later", atMs = 3_000)
        answersSaves = { awaitCancellation() }
        assertEquals("device" to "here later", withTimeout(5_000) { opensOn(sendAtMostMs = 100) })
    }

    /** Many phones are a second or two ahead, and the last page is sent as soon as the reader closes. */
    @Test fun aPageFromAClockThatIsAheadIsNotLost() = runBlocking<Unit> {
        saved = Saved("8", "elsewhere", 1_000)
        turnTo("here", atMs = nowMs + 1_500)
        assertEquals("device" to "here", opensOn())
        nowMs += 2_000
        assertEquals("server" to "here", opensOn())
        assertEquals(101_500, saved?.atMs)
    }

    @Test fun aPageTurnedToWhileTheServerIsAskedCounts() = runBlocking<Unit> {
        saved = Saved("8", "elsewhere", 1_000)
        answersReads = { turnTo("here", atMs = 2_000); true }
        assertEquals("device" to "here", opensOn())
        // Also when it has been sent by the time the answer comes.
        engine.drainOnce()
        answersReads = { turnTo("here later", atMs = 3_000); engine.drainOnce(); true }
        assertEquals("device" to "here later", opensOn())
    }

    @Test fun anAnswerWithoutAPlaceMeansTheBeginning() = runBlocking<Unit> {
        turnTo("here", atMs = 1_000)
        engine.drainOnce()
        saved = null
        assertEquals("server" to null, opensOn())
    }

    @Test fun withoutAnAnswerItOpensWhereItWasLeftHere() = runBlocking<Unit> {
        turnTo("here", atMs = 1_000)
        engine.drainOnce()
        saved = Saved("8", "elsewhere", 2_000)
        answersReads = { false }
        assertEquals("device" to "here", opensOn())
    }

    @Test fun afterAChangeOfProfileThereIsNoAnswer() = runBlocking<Unit> {
        var active = scope
        val shared = RoomUserItemStateRepository(db, { active })
        val other = scope.copy(profileId = "other")
        active = other
        shared.recordEbookProgress("ebook", 7, "theirs", 0.4)
        active = scope
        answersReads = { active = other; true }
        assertNull(EbookPlaces(shared, EbookReaderRepository(EbookReaderApi(api), api), { active }).last("ebook"))
    }

    /** By itself, or as the ebook that the card of its book opens. */
    @Test fun unreadDropsThePageThatWaitsButNotOneTurnedToAfterwards() = runBlocking<Unit> {
        for (mark in listOf(PersonalWrite.Watched("ebook", false), PersonalWrite.Watched("book", false, MarkedBook(ebookId = "ebook")))) {
            turnTo("before", atMs = ++nowMs)
            device.completePersonalWrite(assertNotNull(device.beginPersonalWrite(mark)))
            assertEquals("server" to null, opensOn(), mark.itemId)
            assertNull(saved)

            val next = assertNotNull(device.beginPersonalWrite(mark))
            turnTo("after", atMs = ++nowMs)
            device.completePersonalWrite(next)
            assertEquals("server" to "after", opensOn(), mark.itemId)
            saved = null
        }
    }

    private companion object {
        const val FROM_THE_FUTURE = """{"type":"https://siloserver.org/docs/api/v2/problems/validation_failed","title":"Validation failed","status":422,""" +
            """"detail":"updated_at must not be in the future","errors":[{"location":"body.updated_at","code":"invalid","detail":"updated_at must not be in the future"}]}"""
    }
}
