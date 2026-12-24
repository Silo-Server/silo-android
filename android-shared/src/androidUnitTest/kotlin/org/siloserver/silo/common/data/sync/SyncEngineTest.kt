package org.siloserver.silo.common.data.sync

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import org.siloserver.silo.common.data.db.SiloDatabase
import org.siloserver.silo.common.data.db.entity.DirtyOperationEntity
import org.siloserver.silo.common.data.db.entity.UserItemStateEntity
import io.ktor.client.engine.mock.toByteArray
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.api.PersonalDataApi
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
class SyncEngineTest {

    private val db = Room.inMemoryDatabaseBuilder(
        ApplicationProvider.getApplicationContext(),
        SiloDatabase::class.java,
    ).allowMainThreadQueries().build()

    private var clock = 1_000L

    private val snapshot = AuthScopeSnapshot(
        serverId = "s1",
        profileId = "p1",
        serverUrl = "https://s1.example",
        profileToken = "pt",
    )

    private val tokens = object : org.siloserver.silo.network.TokenManager by org.siloserver.silo.network.TokenManagerImpl() {
        override suspend fun snapshotCurrentScope() = snapshot
    }
    private val ebookApi = org.siloserver.silo.network.api.EbookReaderApi(
        org.siloserver.silo.network.apiv2.EbookReaderV2Api(
            HttpClient(MockEngine { error("No ebook request expected") }), tokens, org.siloserver.silo.network.apiv2.ApiV2Gate.Unrestricted,
        ),
    )

    @AfterTest
    fun tearDown() = db.close()

    private var progressResult = SUCCESS
    private var progressFailure: Throwable? = null
    private val progressBodies = mutableListOf<String>()
    private var serverProgress: String? = null
    private val progressApi = PersonalDataApi(
        HttpClient(MockEngine { request ->
            // Its clock isn't known here, so a sample goes out with its own time.
            if (request.method == HttpMethod.Get) {
                return@MockEngine serverProgress?.let {
                    respond(it, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                } ?: respond("", HttpStatusCode.ServiceUnavailable)
            }
            progressBodies += String(request.body.toByteArray())
            progressFailure?.let { throw it }
            respond("{\"items\":[$progressResult]}", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }) { install(ContentNegotiation) { json(SiloJson) } },
        org.siloserver.silo.network.apiv2.ApiV2Gate.Unrestricted,
        tokens,
    )
    private fun progressEngine() = SyncEngine(db, progressApi, ebookApi, { snapshot }, now = { clock })

    private suspend fun queueDownloadPosition(unseen: LongRange? = null) {
        db.userItemStateDao().upsert(UserItemStateEntity("s1", "", "p1", "c1", 7, 646.5, 1453.0, "audio", null, null, null,
            clientUpdatedAtMs = 5_000L, serverUpdatedAtMs = null, positionUpdatedAtMs = 5_000L))
        db.dirtyOperationDao().insert(DirtyOperationEntity(
            opKind = OutboxOperation.SET_POSITION, serverId = "s1", accountId = "", profileId = "p1",
            targetContentId = "c1", targetFileId = 7, coalesceKey = "s1||p1|c1|SET_POSITION|4000",
            idempotencyKey = "download", opVersion = 2,
            payloadJson = OutboxOperation.encodePositionPayload(646.5, 1453.0, unseen), createdAtMs = 5_000L,
        ))
    }
    private suspend fun storedPosition() = db.userItemStateDao().get("s1", "", "p1", "c1", 7)?.positionSeconds
    private suspend fun unsentPositions(includeSent: Boolean = false) =
        db.userItemStateDao().pendingProgressForContentIds("s1", "", "p1", listOf("c1"), includeSent)

    @Test
    fun downloadProgressIsSentWithItsEventTimeAndThenStopsOverridingTheServer() = runTest {
        queueDownloadPosition()

        assertEquals(1, progressEngine().drainOnce().synced)

        val body = progressBodies.single()
        assertTrue("\"position_ms\":646500" in body && "\"updated_at\":\"1970-01-01T00:00:05Z\"" in body, body)
        assertEquals(0, db.dirtyOperationDao().count())
        val row = db.userItemStateDao().get("s1", "", "p1", "c1", 7)
        assertTrue(unsentPositions().isEmpty(), "the server's answer stands once it has the position")
        assertEquals(646.5, row?.positionSeconds, "kept as the offline resume point")
        assertEquals(5_000L, row?.serverUpdatedAtMs, "marked sent, so online the server's answer stands")
        assertEquals("audio", row?.audioFingerprint)
    }

    @Test
    fun downloadProgressStaysQueuedUntilTheServerStoresOrRefusesIt() = runTest {
        queueDownloadPosition()
        // HTTP 200 with a per-item storage failure is not a refusal.
        progressResult = failure(500)
        assertEquals(1, progressEngine().drainOnce().retriable)
        assertEquals(646.5, storedPosition())
        assertEquals(1, db.dirtyOperationDao().count())

        // A title the server no longer has is refused for good.
        progressResult = failure(404)
        clock = 10_000_000L
        assertEquals(1, progressEngine().drainOnce().dropped)
        assertEquals(0.0, storedPosition())
        assertEquals(0, db.dirtyOperationDao().count())
    }

    @Test
    fun downloadProgressWhoseSendMayHaveBeenAppliedIsSentAgainNotDropped() = runTest {
        queueDownloadPosition()
        // No answer after the request left: the server may or may not have it.
        progressFailure = io.ktor.client.plugins.HttpRequestTimeoutException("/api/v2/sync/progress", 60_000L)
        assertEquals(1, progressEngine().drainOnce().retriable)
        assertEquals(646.5, storedPosition(), "the position stays until the server confirms it")
        assertEquals(1, db.dirtyOperationDao().count())
        // It may have arrived: it no longer beats the server at start, but stays the offline resume point.
        assertTrue(unsentPositions().isEmpty())
        assertEquals(1, unsentPositions(includeSent = true).size)

        progressFailure = null
        clock = 10_000_000L
        assertEquals(1, progressEngine().drainOnce().synced)
        // The same event time both times, so a repeat is a no-op on the server.
        assertEquals(1, progressBodies.distinct().size)
        assertTrue(unsentPositions().isEmpty())
    }

    @Test
    fun downloadProgressThatNeverConnectedStillBeatsTheServer() = runTest {
        queueDownloadPosition()
        progressFailure = java.net.ConnectException("Connection refused")

        assertEquals(1, progressEngine().drainOnce().retriable)

        assertEquals(1, unsentPositions().size, "nothing reached the server")
    }

    @Test
    fun aRunStartedWithoutTheServerKeepsAFurtherPlaceItNeverSaw() = runTest {
        fun saved(second: Int, position: Int) =
            """{"items":[{"media_item_id":"c1","position_seconds":$position,"duration_seconds":1453,"completed":false,""" +
                """"updated_at":"1970-01-01T00:00:0${second}Z"}],"page":{"has_more":false}}"""
        // Started at 4 s from a place known at 1 s. Another device went further at 3 s.
        queueDownloadPosition(unseen = 1_000L..4_000L)
        assertEquals(1, progressEngine().drainOnce().retriable, "no answer to compare with yet")

        serverProgress = saved(second = 3, position = 900)
        clock = 10_000_000L
        assertEquals(1, progressEngine().drainOnce().dropped)
        assertTrue(progressBodies.isEmpty())

        // Behind this run, or known when it started: the newest watching counts.
        for (known in listOf(saved(second = 3, position = 300), saved(second = 1, position = 900))) {
            progressBodies.clear()
            serverProgress = known
            queueDownloadPosition(unseen = 1_000L..4_000L)
            assertEquals(1, progressEngine().drainOnce().synced)
            assertEquals(1, progressBodies.size)
        }
    }

    @Test
    fun aSecondRunWithoutTheServerIsNotMeasuredAgainstTheFirst() = runTest {
        // Finished at 5 s, then started again at 8 s and stopped part way.
        queueDownloadPosition()
        val first = db.dirtyOperationDao().dueTargetHeads("s1", "", "p1", Long.MAX_VALUE, 10).single()
        db.dirtyOperationDao().insert(first.copy(
            id = 0, coalesceKey = "s1||p1|c1|SET_POSITION|8000", idempotencyKey = "second", createdAtMs = 9_000L,
            payloadJson = OutboxOperation.encodePositionPayload(200.0, 1453.0, unseen = 1_000L..8_000L),
        ))
        serverProgress = """{"items":[{"media_item_id":"c1","position_seconds":0,"completed":true,""" +
            """"updated_at":"1970-01-01T00:00:05Z"}],"page":{"has_more":false}}"""

        assertEquals(2, progressEngine().drainOnce().synced)
        assertTrue("\"position_ms\":200000" in progressBodies.last(), progressBodies.last())
    }

    @Test
    fun downloadProgressStrandedInFlightIsSentAgainNotDropped() = runTest {
        queueDownloadPosition()
        val op = db.dirtyOperationDao().dueTargetHeads("s1", "", "p1", Long.MAX_VALUE, 10).single()
        db.dirtyOperationDao().claim(op.id) // the worker was stopped after claiming it

        assertEquals(1, progressEngine().drainOnce().synced)

        assertTrue("\"updated_at\":\"1970-01-01T00:00:05Z\"" in progressBodies.single())
        assertEquals(0, db.dirtyOperationDao().count())
        assertTrue(unsentPositions().isEmpty())
    }

    private companion object {
        const val SUCCESS = """{"index":0,"media_item_id":"c1","status":"success"}"""
        fun failure(status: Int) =
            """{"index":0,"media_item_id":"c1","status":"failure","failure":{"type":"x","title":"t","status":$status,"detail":"d"}}"""
    }
}
