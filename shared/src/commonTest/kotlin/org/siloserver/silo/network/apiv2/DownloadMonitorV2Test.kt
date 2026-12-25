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

class DownloadMonitorV2Test {
    private val scope = AuthScopeSnapshot("server", "profile", "https://example.invalid", null, identityGeneration = 1)
    private val tokens = object : TokenManager by TokenManagerImpl() { override suspend fun snapshotCurrentScope() = scope }
    private val devices = object : DeviceMetadataProvider { override suspend fun current() = SiloDeviceMetadata("device", "test", "android") }

    private fun monitorJson(id: String = "m1", etag: String = "v1", active: Boolean = true) =
        """{"id":"$id","series_id":"series","mode":"future","season_numbers":[],"delete_watched":false,"max_storage_bytes":0,"quality":"original","active":$active,"created_at":"2026-01-01T00:00:00Z","updated_at":"2026-01-01T00:00:00Z","etag":"$etag"}"""
    private val monitor = SeriesMonitor("m1", "series", "future", null, emptyList(), 0, "original", true, "v1")

    private suspend fun api(
        handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData,
        block: suspend (DownloadMonitorV2Api) -> Unit,
    ) {
        val client = HttpClient(MockEngine(handler)) { install(ContentNegotiation) { json(SiloJson) } }
        try { block(DownloadMonitorV2Api(client, tokens, devices, ApiV2Gate.Unrestricted)) } finally { client.close() }
    }

    private fun MockRequestHandleScope.reply(body: String, status: HttpStatusCode = HttpStatusCode.OK) =
        respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))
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
}
