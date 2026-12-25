package org.siloserver.silo.network.api

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.siloserver.silo.model.auth.AccountIdentity
import org.siloserver.silo.model.auth.LoginResponse
import org.siloserver.silo.model.auth.OAuthHandshakeCapabilities
import org.siloserver.silo.model.auth.SignInOptions
import org.siloserver.silo.model.auth.SignInProvider
import org.siloserver.silo.model.auth.SignInProviders
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeAttributeKey
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.FreshSiloAuthAttributeKey
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.SingleAttemptAttributeKey
import org.siloserver.silo.network.SkipSiloAuthAttributeKey
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.repository.ExternalSignInRepository
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * External sign-in on the wire: what the apps send to silo-server's
 * `listAuthProviders`, `completeOAuthLogin`, `signInWithNetworkIdentity`,
 * the identity operations and the two password-confirmed links
 * (`linkAccountIdentityWithCredentials`, `linkAccountIdentityWithNetwork`),
 * and how each refusal comes back.
 */
class ExternalSignInApiTest {
    private val scope = AuthScopeSnapshot("server-a", "p1", "https://silo.example.test", null, identityGeneration = 1)

    private fun api(handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData): Pair<HttpClient, ExternalSignInApi> {
        val client = HttpClient(MockEngine(handler)) { install(ContentNegotiation) { json(SiloJson) } }
        return client to DefaultExternalSignInApi(client, ApiV2Gate.Unrestricted)
    }

    private fun MockRequestHandleScope.json(body: String, status: HttpStatusCode = HttpStatusCode.OK) =
        respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))

    private fun MockRequestHandleScope.problem(code: String, status: Int, location: String? = null) = respond(
        buildString {
            append("""{"type":"https://siloserver.org/docs/api/v2/problems/$code","title":"x","status":$status,"detail":"d"""")
            if (location != null) append(""","errors":[{"location":"$location","code":"invalid","detail":"x"}]""")
            append("}")
        },
        HttpStatusCode.fromValue(status),
        headersOf(HttpHeaders.ContentType, "application/problem+json"),
    )

    private fun HttpRequestData.jsonBody() = Json.parseToJsonElement((body as TextContent).text).jsonObject

    @Test
    fun nativeCompletionSendsTheVerifierOnceAndReturnsTheUser() = runTest {
        val (client, api) = api { request ->
            assertEquals(HttpMethod.Post, request.method)
            assertEquals("https://silo.example.test/api/v2/auth/oauth/complete", request.url.toString())
            assertEquals(true, request.attributes.getOrNull(SkipSiloAuthAttributeKey))
            assertEquals(true, request.attributes.getOrNull(SingleAttemptAttributeKey))
            val body = request.jsonBody()
            assertEquals("one-time", body["code"]?.jsonPrimitive?.content)
            assertEquals("v".repeat(43), body["code_verifier"]?.jsonPrimitive?.content)
            json(
                """{"access_token":"acc","refresh_token":"ref","expires_in":3600,"next":"/",
                   "user":{"id":"1","username":"alice","email":"a@example.test","role":"user"}}""",
            )
        }
        try {
            val login = assertIs<ApiResult.Success<*>>(api.completeOAuthLogin("https://silo.example.test", "one-time", "v".repeat(43)))
            assertEquals("alice", (login.data as org.siloserver.silo.model.auth.LoginResponse).user.username)
        } finally { client.close() }
    }

    /**
     * The sign-in posts `{}` as JSON (the server answers 415 without it) to
     * the listed path on the app's own saved base, which may carry a reverse
     * proxy's prefix, and lands the same token pair as `login`.
     */
    @Test
    fun networkSignInPostsAnEmptyJsonObjectBelowTheSavedBase() = runTest {
        val (client, api) = api { request ->
            assertEquals(HttpMethod.Post, request.method)
            assertEquals("https://silo.tailnet.ts.net/silo/api/v2/auth/network/5/sign-in", request.url.toString())
            assertEquals(true, request.attributes.getOrNull(SkipSiloAuthAttributeKey), "no bearer: this is a sign-in")
            assertEquals(true, request.attributes.getOrNull(SingleAttemptAttributeKey), "never retried")
            assertNull(request.headers[HttpHeaders.Authorization])
            assertEquals(ContentType.Application.Json, request.body.contentType?.withoutParameters())
            assertEquals("{}", (request.body as TextContent).text)
            json(
                """{"access_token":"acc","refresh_token":"ref","expires_in":3600,
                   "user":{"id":"1","username":"laura","email":"laura@example.test","role":"user"}}""",
            )
        }
        try {
            val login = assertIs<ApiResult.Success<LoginResponse>>(
                api.signInWithNetworkIdentity("https://silo.tailnet.ts.net/silo/", "/api/v2/auth/network/5/sign-in"),
            ).data
            assertEquals("acc", login.accessToken)
            assertEquals("ref", login.refreshToken)
            assertEquals(3600L, login.expiresIn)
            assertEquals("laura", login.user.username)
        } finally { client.close() }
    }

    @Test
    fun linkTicketConfirmsThePasswordThroughTheAccountScope() = runTest {
        val (client, api) = api { request ->
            assertEquals("/api/v2/account/identities/link-ticket", request.url.encodedPath)
            assertEquals(scope, request.attributes.getOrNull(AuthScopeAttributeKey))
            assertEquals(true, request.attributes.getOrNull(FreshSiloAuthAttributeKey))
            assertEquals(true, request.attributes.getOrNull(SingleAttemptAttributeKey))
            val body = request.jsonBody()
            assertEquals("3", body["installation_id"]?.jsonPrimitive?.content)
            if (body["password"]?.jsonPrimitive?.content == "right") {
                json("""{"ticket":"t-123","expires_at":"2026-01-02T03:09:05.678Z"}""")
            } else {
                problem("validation_failed", 422, "body.password")
            }
        }
        try {
            val ticket = assertIs<ApiResult.Success<*>>(api.createLinkTicket(scope, "3", "right"))
            assertFalse(ticket.data.toString().contains("t-123"), "the ticket stays out of logs")
            val wrong = assertIs<ApiResult.Error>(api.createLinkTicket(scope, "3", "wrong"))
            assertEquals(DefaultExternalSignInApi.WRONG_PASSWORD, wrong.error)
        } finally { client.close() }
    }

    @Test
    fun linkWithCredentialsSendsAllFourMembersAndReadsTheCreatedIdentity() = runTest {
        val (client, api) = api { request ->
            assertEquals(HttpMethod.Post, request.method)
            assertEquals("/api/v2/account/identities/link-credentials", request.url.encodedPath)
            assertEquals(scope, request.attributes.getOrNull(AuthScopeAttributeKey))
            assertEquals(true, request.attributes.getOrNull(SingleAttemptAttributeKey))
            val body = request.jsonBody()
            assertEquals(setOf("installation_id", "password", "username", "directory_password"), body.keys)
            assertEquals("6", body["installation_id"]?.jsonPrimitive?.content)
            assertEquals("local-pw", body["password"]?.jsonPrimitive?.content)
            assertEquals("alice", body["username"]?.jsonPrimitive?.content)
            assertEquals("dir-pw", body["directory_password"]?.jsonPrimitive?.content)
            respond(
                """{"id":"9","installation_id":"6","provider_id":"plugin:6:ldap","provider_name":"Directory",
                   "username":"alice","email":"","display_name":"Alice","linked_at":"2026-01-02T03:04:05.678Z",
                   "last_sign_in_at":null}""",
                HttpStatusCode.Created,
                headersOf(HttpHeaders.ContentType to listOf("application/json"), HttpHeaders.Location to listOf("/api/v2/account/identities")),
            )
        }
        try {
            val linked = assertIs<ApiResult.Success<AccountIdentity>>(api.linkWithCredentials(scope, "6", "local-pw", "alice", "dir-pw"))
            assertEquals("Directory", linked.data.providerName)
            assertNull(linked.data.lastSignInAt)
        } finally { client.close() }
    }

    @Test
    fun wireModelsNeverPrintSecrets() {
        val strings = listOf(
            CompleteOAuthLoginV2(code = "secret-code", codeVerifier = "secret-verifier").toString(),
            LinkTicketRequestV2(installationId = "3", password = "secret-pw").toString(),
            LinkCredentialsRequestV2("6", "secret-pw", "secret-user", "secret-dir").toString(),
            LinkNetworkRequestV2(installationId = "5", password = "secret-pw").toString(),
        )
        strings.forEach { assertFalse(it.contains("secret"), it) }
    }
}

class SignInOptionsTest {
    private val local = SignInProvider("local", "Silo account", SignInProvider.Mode.Credentials, true, null, null, null)
    private val ldap = SignInProvider("plugin:6:ldap", "Directory", SignInProvider.Mode.Credentials, false, null, "6", null)
    private val oidc = SignInProvider(
        "plugin:5:oidc", "Keycloak", SignInProvider.Mode.OAuth, false, null, "5",
        "/api/v2/auth/oauth/5/native/start",
    )
    private val native = OAuthHandshakeCapabilities(available = true, native = true, linking = true)

    @Test
    fun ldapKeepsThePasswordFormWithoutAProviderField() {
        // Local sign-in off, directory on: the password form stays, and it
        // is the server that routes a password login to the directory.
        val options = SignInOptions.of(SignInProviders(listOf(ldap), passwordLogin = true), native)
        assertTrue(options.showPasswordForm)
        assertEquals(ldap, options.directoryProvider)
        // The server can't reset a directory's password.
        assertEquals(false, options.takesLocalPassword)
        // Even if a server said password_login=false, a listed credentials provider takes a password.
        assertTrue(SignInOptions.of(SignInProviders(listOf(ldap), passwordLogin = false), native).showPasswordForm)
    }

    @Test
    fun optionsAreUnknownOnlyWhenTheServerCouldNotBeAsked() = runTest {
        suspend fun optionsWith(
            providers: ApiResult<SignInProviders>,
            handshake: ApiResult<OAuthHandshakeCapabilities>,
        ): SignInOptions? = ExternalSignInRepository(StubDiscovery(providers, handshake)).signInOptions("https://silo.example.test")

        val listed = ApiResult.Success(SignInProviders(listOf(local, oidc), passwordLogin = true))
        val offline = ApiResult.NetworkError(RuntimeException("offline"))
        assertNull(optionsWith(offline, ApiResult.Success(native)), "a network failure leaves the options unknown")
        assertNull(optionsWith(listed, offline))
        assertEquals(SignInOptions.PasswordOnly, optionsWith(ApiResult.Error(404, "not_found", ""), ApiResult.Success(native)))
        assertEquals(
            SignInOptions.PasswordOnly,
            optionsWith(ApiResult.Error(0, ApiV2Gate.UPDATE_REQUIRED_ERROR, ""), ApiResult.Success(native)),
        )
        val noHandshake = optionsWith(listed, ApiResult.Error(404, "not_found", ""))
        assertTrue(noHandshake!!.oauthProviders.isEmpty(), "a server without the handshake shows no provider buttons")
        assertEquals(listOf(oidc), optionsWith(listed, ApiResult.Success(native))!!.oauthProviders)
    }

    private class StubDiscovery(
        private val providers: ApiResult<SignInProviders>,
        private val handshake: ApiResult<OAuthHandshakeCapabilities>,
    ) : ExternalSignInApi {
        override suspend fun listProviders(serverUrl: String) = providers
        override suspend fun oauthCapabilities(serverUrl: String) = handshake
        override suspend fun externalSignInCapabilities(scope: AuthScopeSnapshot) = TODO()
        override suspend fun completeOAuthLogin(serverUrl: String, code: String, codeVerifier: String) = TODO()
        override suspend fun signInWithNetworkIdentity(serverUrl: String, signInPath: String) = TODO()
        override suspend fun listIdentities(scope: AuthScopeSnapshot) = TODO()
        override suspend fun deleteIdentity(scope: AuthScopeSnapshot, identityId: String) = TODO()
        override suspend fun createLinkTicket(scope: AuthScopeSnapshot, installationId: String, password: String) = TODO()
        override suspend fun completeLink(scope: AuthScopeSnapshot, code: String, codeVerifier: String) = TODO()
        override suspend fun linkWithCredentials(
            scope: AuthScopeSnapshot,
            installationId: String,
            password: String,
            username: String,
            directoryPassword: String,
        ) = TODO()
        override suspend fun linkWithNetwork(scope: AuthScopeSnapshot, installationId: String, password: String) = TODO()
    }
}
