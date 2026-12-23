package org.siloserver.silo.network.api

import org.siloserver.silo.network.apiv2.ApiV2Gate

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.model.notifications.*
import org.siloserver.silo.network.*
import kotlin.test.*

class PushRegistrationApiTest {
    private var owner = AuthScopeSnapshot("server", "profile", "https://example.invalid", "pin", identityGeneration = 1)
    private val tokens = object : TokenManager by TokenManagerImpl() { override suspend fun snapshotCurrentScope() = owner }
    private val request = PushDeviceRegisterRequest("android", "t".repeat(80), "device", "private_push")
    private val key = "k".repeat(43)
    private val receipt = """{"generation":"9007199254740993","registration_id":"opaque:r","server_device_id":"opaque:d","push_mode":"private_push"}"""
    @Test fun exactReceiptAndHeadersSingleSend() = runTest {
        val expected = owner
        val client = HttpClient(MockEngine {
            assertEquals("/api/v2/notifications/push/devices", it.url.encodedPath)
            assertEquals(key, it.headers["X-Push-Installation-Key"])
            assertEquals("9007199254740993", it.headers["X-Push-Generation"])
            assertEquals(expected, it.attributes[AuthScopeAttributeKey])
            assertTrue(it.attributes[SingleAttemptAttributeKey]); assertTrue(it.attributes[RequireSiloAuthAttributeKey])
            assertFalse(it.url.toString().contains(key))
            respond(receipt, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType,"application/json"))
        }) { install(ContentNegotiation) { json(SiloJson) } }
        try {
            val r = assertIs<ApiResult.Success<PushDeviceRegisterResponse>>(DefaultPushRegistrationApi(client, tokens, ApiV2Gate.Unrestricted).register(request,key,9007199254740993,expected)).data
            assertEquals("opaque:r",r.id); assertEquals("opaque:d",r.serverDeviceId); assertEquals("9007199254740993",r.generation)
            assertNull(r.serverId, "servers that predate server_id")
        } finally { client.close() }
    }
    @Test fun retirementCarriesOnlyTheKeyAndGenerationAndRequiresAReceiptForThatGeneration() = runTest {
        var body = """{"generation":"7","removed":true}"""
        var status = HttpStatusCode.OK
        val client = HttpClient(MockEngine {
            assertEquals(HttpMethod.Post, it.method)
            assertEquals("https://cabin.invalid/api/v2/notifications/push/devices/device%2Fone/retire", it.url.toString())
            assertEquals(key, it.headers["X-Push-Installation-Key"]); assertEquals("7", it.headers["X-Push-Generation"])
            // No login of any kind: the auth plugin attaches no credentials to it.
            assertTrue(it.attributes[SkipSiloAuthAttributeKey]); assertNull(it.attributes.getOrNull(AuthScopeAttributeKey))
            assertTrue(it.attributes[SingleAttemptAttributeKey])
            respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))
        }) { install(ContentNegotiation) { json(SiloJson) } }
        try {
            val api = DefaultPushRegistrationApi(client, tokens, ApiV2Gate.Unrestricted)
            suspend fun retire() = api.retire("https://cabin.invalid/", "device/one", key, 7)
            assertIs<ApiResult.Success<Unit>>(retire())
            for (bad in listOf("""{"generation":"6","removed":true}""", """{"generation":7,"removed":true}""", """{"generation":"7","removed":false}""", "{}")) {
                body = bad; assertEquals("invalid_response", assertIs<ApiResult.Error>(retire()).error, bad)
            }
            body = "{}"
            for (refused in listOf(HttpStatusCode.NotFound, HttpStatusCode.Forbidden, HttpStatusCode.Conflict)) {
                status = refused; assertEquals(refused.value, assertIs<ApiResult.Error>(retire()).code)
            }
        } finally { client.close() }
    }
}
