package org.siloserver.silo.issues

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import org.siloserver.silo.network.*
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.network.apiv2.IssuesApi
import kotlin.test.*

class IssueReplayTest {
    @Test fun authAndEngineDoNotResendComments() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val paths = CopyOnWriteArrayList<String>()
        server.createContext("/") { exchange ->
            exchange.use {
                paths += it.requestURI.path
                it.requestBody.readBytes()
                it.responseHeaders.add("Retry-After", "0")
                it.sendResponseHeaders(if (paths.size == 1) 503 else 401, -1)
            }
        }
        server.start()
        val url = "http://127.0.0.1:${server.address.port}"
        val owner = AuthScopeSnapshot("s", "p", url, null, identityGeneration = 1)
        val tokens = object : TokenManager by TokenManagerImpl() {
            override suspend fun snapshotCurrentScope() = owner
            override suspend fun getAccessTokenForScope(scope: AuthScopeSnapshot) = "token"
            override suspend fun getRefreshTokenForScope(scope: AuthScopeSnapshot) = "refresh"
        }
        val consent = object : CleartextOriginConsent {
            override suspend fun isApproved(origin: String) = origin == canonicalHttpOrigin(url)
        }
        val client = createSiloClient(tokens, cleartextOriginConsent = consent, retryOnConnectionFailure = false)
        try {
            val api = IssuesApi(client, ApiV2Gate.Unrestricted, tokens)
            for (status in listOf(503, 401)) {
                assertEquals(status, assertIs<ApiResult.Error>(api.comment(owner, "r", "note", false)).code)
            }
            assertEquals(List(2) { "/api/v2/issues/r/comments" }, paths.toList())
        } finally {
            client.close()
            server.stop(0)
        }
    }
}
