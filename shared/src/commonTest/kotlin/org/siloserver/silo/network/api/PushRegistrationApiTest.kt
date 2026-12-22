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
    @Test fun receiptNamesTheServerDeploymentButAMalformedOneNeverFailsRegistration() = runTest {
        var body = receipt.replace("}", ""","server_id":"deploy-1"}""")
        val client = HttpClient(MockEngine { respond(body,HttpStatusCode.OK,headersOf(HttpHeaders.ContentType,"application/json")) }) {
            install(ContentNegotiation) { json(SiloJson) }
        }
        try {
            val api = DefaultPushRegistrationApi(client, tokens, ApiV2Gate.Unrestricted)
            assertEquals("deploy-1", assertIs<ApiResult.Success<PushDeviceRegisterResponse>>(api.register(request,key,9007199254740993,owner)).data.serverId)
            body = receipt.replace("}", ""","server_id":7}""")
            assertNull(assertIs<ApiResult.Success<PushDeviceRegisterResponse>>(api.register(request,key,9007199254740993,owner)).data.serverId)
        } finally { client.close() }
    }
    @Test fun rejectsNumericMismatchedMissingAndWrongStatusReceipts() = runTest {
        var body = receipt
        var status = HttpStatusCode.OK
        val client = HttpClient(MockEngine { respond(body,status,headersOf(HttpHeaders.ContentType,"application/json")) }) {
            install(ContentNegotiation) { json(SiloJson) }
        }
        try {
            val api = DefaultPushRegistrationApi(client, tokens, ApiV2Gate.Unrestricted)
            for (bad in listOf("{}", receipt.replace("\"9007199254740993\"","9007199254740993"), receipt.replace("9007199254740993","2"),receipt.replace("private_push","off"),receipt.replace("opaque:r",""))) {
                body=bad; assertIs<ApiResult.Error>(api.register(request,key,9007199254740993,owner))
            }
            body=receipt; status=HttpStatusCode.Accepted
            assertFalse(api.register(request,key,9007199254740993,owner) is ApiResult.Success)
        } finally { client.close() }
    }
    @Test fun removalRequires204AndCapturedPathAndHeaders() = runTest {
        var status = HttpStatusCode.NoContent
        val client = HttpClient(MockEngine {
            assertEquals("/api/v2/notifications/push/devices/device%2Fone",it.url.encodedPath)
            assertEquals(HttpMethod.Delete,it.method); assertEquals("1",it.headers["X-Push-Generation"])
            assertTrue(it.attributes[SingleAttemptAttributeKey])
            respond("",status)
        })
        try {
            val api=DefaultPushRegistrationApi(client, tokens, ApiV2Gate.Unrestricted)
            assertIs<ApiResult.Success<Unit>>(api.delete("device/one",key,1,owner))
            status=HttpStatusCode.OK; assertFalse(api.delete("device/one",key,1,owner) is ApiResult.Success)
        } finally { client.close() }
    }
    @Test fun refusalIsSingleSendAndLatePinCannotPublish() = runTest {
        var sends=0
        var late=false
        val client=HttpClient(MockEngine {
            sends++; if(late) owner=owner.copy(profileToken="new")
            respond(if(late) receipt else "{}",if(late) HttpStatusCode.OK else HttpStatusCode.Unauthorized,headersOf(HttpHeaders.ContentType,"application/json"))
        }) { install(ContentNegotiation) { json(SiloJson) } }
        try {
            val api=DefaultPushRegistrationApi(client, tokens, ApiV2Gate.Unrestricted)
            assertIs<ApiResult.Error>(api.register(request,key,9007199254740993,owner)); assertEquals(1,sends)
            late=true; val captured=owner
            assertIs<ApiResult.Error>(api.register(request,key,9007199254740993,captured)); assertEquals(2,sends)
            assertIs<ApiResult.Error>(api.register(request,key,9007199254740993,captured)); assertEquals(2,sends)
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
    @Test fun resetActsForTheCapturedLoginWithTheKeyAndNoGenerationOrBody() = runTest {
        var body = """{"reset":true}"""
        val client = HttpClient(MockEngine {
            assertEquals(HttpMethod.Post, it.method)
            assertEquals("/api/v2/notifications/push/devices/device%2Fone/reset", it.url.encodedPath)
            assertEquals(key, it.headers["X-Push-Installation-Key"]); assertNull(it.headers["X-Push-Generation"])
            assertEquals(owner, it.attributes[AuthScopeAttributeKey]); assertTrue(it.attributes[RequireSiloAuthAttributeKey])
            assertTrue(it.attributes[SingleAttemptAttributeKey]); assertEquals(0, it.body.toByteArray().size)
            respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }) { install(ContentNegotiation) { json(SiloJson) } }
        try {
            val api = DefaultPushRegistrationApi(client, tokens, ApiV2Gate.Unrestricted)
            assertEquals(true, assertIs<ApiResult.Success<Boolean>>(api.reset("device/one", key, owner)).data)
            body = """{"reset":false}"""
            assertEquals(false, assertIs<ApiResult.Success<Boolean>>(api.reset("device/one", key, owner)).data)
            for (bad in listOf("{}", """{"reset":"true"}""")) {
                body = bad; assertEquals("invalid_response", assertIs<ApiResult.Error>(api.reset("device/one", key, owner)).error, bad)
            }
        } finally { client.close() }
    }
    @Test fun capabilityRequiresOrderedRevisionPlatformAndStorage() = runTest {
        var body="""{"revision":"4bc701e0","state":"available","allowed":true,"registration_available":true,"platforms":["android"]}"""
        val client=HttpClient(MockEngine {
            assertEquals("/api/v2/notifications/push/devices/capabilities",it.url.encodedPath)
            respond(body,HttpStatusCode.OK,headersOf(HttpHeaders.ContentType,"application/json"))
        })
        try {
            val api=DefaultPushRegistrationApi(client, tokens, ApiV2Gate.Unrestricted)
            assertEquals(PushRegistrationCapability(true,false),assertIs<ApiResult.Success<PushRegistrationCapability>>(api.capability(owner)).data,"a server that predates binding")
            val advertised=body.replace("}",""","binds_login_session":true}""")
            body=advertised; assertEquals(PushRegistrationCapability(true,true),assertIs<ApiResult.Success<PushRegistrationCapability>>(api.capability(owner)).data)
            body=advertised.replace("""binds_login_session":true""","""binds_login_session":false"""); assertFalse(assertIs<ApiResult.Success<PushRegistrationCapability>>(api.capability(owner)).data.bindsLoginSession)
            body=advertised.replace("""binds_login_session":true""","""binds_login_session":"true""""); assertFalse(assertIs<ApiResult.Success<PushRegistrationCapability>>(api.capability(owner)).data.bindsLoginSession)
            body=advertised.replace("}",""","installation_reset_available":true}"""); assertEquals(PushRegistrationCapability(true,true,true),assertIs<ApiResult.Success<PushRegistrationCapability>>(api.capability(owner)).data)
            body=body.replace("true","false"); assertFalse(assertIs<ApiResult.Success<PushRegistrationCapability>>(api.capability(owner)).data.registrationAvailable)
            body="{}"; assertEquals(PushRegistrationCapability(false,false),assertIs<ApiResult.Success<PushRegistrationCapability>>(api.capability(owner)).data)
        } finally { client.close() }
    }
}
