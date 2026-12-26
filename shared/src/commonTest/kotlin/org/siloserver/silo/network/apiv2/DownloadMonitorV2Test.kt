package org.siloserver.silo.network.apiv2

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.model.download.SeriesMonitor
import org.siloserver.silo.model.download.SeriesMonitorEdit
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.DeviceMetadataProvider
import org.siloserver.silo.network.SiloDeviceMetadata
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.TokenManagerImpl
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Instant

class DownloadMonitorV2Test {
    private val scope = AuthScopeSnapshot("server", "profile", "https://example.invalid", null, identityGeneration = 1)
    private val tokens = object : TokenManager by TokenManagerImpl() { override suspend fun snapshotCurrentScope() = scope }
    private val devices = object : DeviceMetadataProvider { override suspend fun current() = SiloDeviceMetadata("device", "test", "android") }

    private fun monitorJson(id: String = "m1", etag: String = "v1", active: Boolean = true) =
        """{"id":"$id","series_id":"series","mode":"future","season_numbers":[],"delete_watched":false,"max_storage_bytes":0,"quality":"original","active":$active,"created_at":"2026-01-01T00:00:00Z","updated_at":"2026-01-01T00:00:00Z","etag":"$etag"}"""
    private val monitor = SeriesMonitor("m1", "series", "future", null, emptyList(), false, 0, "original", true, "v1")

    private suspend fun api(
        handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData,
        block: suspend (DownloadMonitorV2Api) -> Unit,
    ) {
        val client = HttpClient(MockEngine(handler)) { install(ContentNegotiation) { json(SiloJson) } }
        try { block(DownloadMonitorV2Api(client, tokens, devices, ApiV2Gate.Unrestricted)) } finally { client.close() }
    }

    private fun MockRequestHandleScope.reply(body: String, status: HttpStatusCode = HttpStatusCode.OK) =
        respond(body, status, headersOf(HttpHeaders.ContentType to listOf("application/json"), HttpHeaders.Date to listOf("Thu, 01 Jan 2026 00:00:00 GMT")))
    private suspend fun HttpRequestData.text() = body.toByteArray().decodeToString()

    @Test
    fun onlyAReadTellsAStoppedMonitorFromASeriesThisProfileCannotOpen() = runTest {
        api({ reply("{}", HttpStatusCode.NotFound) }) {
            assertTrue(assertIs<ApiResult.Success<SeriesMonitorSync>>(it.sync(monitor, scope)).data.removed)
        }
        api({ if (it.method == HttpMethod.Get) reply(monitorJson()) else reply("{}", HttpStatusCode.NotFound) }) {
            assertEquals(404, assertIs<ApiResult.Error>(it.sync(monitor, scope)).code)
        }
    }

    @Test
    fun anEditNamesTheValidatorAndOnlyWhatChanged() = runTest {
        api({
            assertEquals("v1", it.headers[HttpHeaders.IfMatch])
            assertEquals("""{"max_storage_bytes":5}""", it.text())
            reply(monitorJson(etag = "v2"))
        }) { assertIs<ApiResult.Success<SeriesMonitor>>(it.update(monitor, SeriesMonitorEdit(maxStorageBytes = 5), scope)) }
    }

    /** What this names, the device may delete. */
    @Test
    fun finishedMeansCompletedSinceThenAndNotBeingWatchedAgain() = runTest {
        fun entry(id: String, day: Int, position: Int = 0) =
            """{"media_item_id":"$id","position_seconds":$position,"duration_seconds":60,"completed":true,"updated_at":"2026-01-0${day}T00:00:00.000Z"}"""
        val cursors = mutableListOf<String?>()
        api({
            assertEquals("completed", it.url.parameters["status"])
            cursors += it.url.parameters["cursor"]
            if (cursors.size == 1) reply("""{"items":[${entry("new", 5)},${entry("again", 4, position = 30)}],"page":{"has_more":true,"next_cursor":"a"}}""")
            else reply("""{"items":[${entry("newer", 3)},${entry("old", 1)}],"page":{"has_more":true,"next_cursor":"b"}}""")
        }) {
            val finished = assertIs<ApiResult.Success<FinishedItems>>(it.finishedSince(Instant.parse("2026-01-02T00:00:00Z"), scope)).data
            assertEquals(setOf("new", "newer"), finished.finishedAt.keys)
        }
        assertEquals(listOf(null, "a"), cursors)
    }
}
