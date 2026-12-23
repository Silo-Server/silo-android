package org.siloserver.silo.android.ui.screens.player

import org.siloserver.silo.network.apiv2.ApiV2Gate

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.network.*
import org.siloserver.silo.network.api.CatalogApi
import org.siloserver.silo.network.apiv2.WatchDetailV2Api
import org.siloserver.silo.repository.CatalogRepository
import kotlin.test.*

class LocalWatchMetadataTest {
    private var owner = AuthScopeSnapshot("s", "p", "https://example.invalid", "pin", identityGeneration = 1)
    private val tokens = object : TokenManager by TokenManagerImpl() { override suspend fun snapshotCurrentScope() = owner }
    private var requests = 0
    private var hook: () -> Unit = {}
    private var current = true
    private suspend fun scenario(block: suspend (CatalogRepository) -> Unit) {
        val client = HttpClient(MockEngine {
            requests++
            assertEquals("/api/v2/watch/movie:a%2Fb", it.url.encodedPath)
            assertEquals(owner, it.attributes[AuthScopeAttributeKey])
            hook()
            respond("""{"content_id":"movie:a/b","type":"movie","title":"Online","versions":[{"file_id":"42","duration_seconds":123}]}""",
                HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        })
        try { block(CatalogRepository(CatalogApi(client, watchDetail = WatchDetailV2Api(client, tokens, ApiV2Gate.Unrestricted)))) } finally { client.close() }
    }
    private suspend fun read(repo: CatalogRepository, original: AuthScopeSnapshot? = owner, server: String = "s") =
        loadLocalWatchMetadata(repo, original, server, "p", "movie:a/b") { current }

    @Test fun missingOrMismatchedOwnerSkipsNetworkAndLatePinOrRunDiscards() = runTest { scenario { repo ->
        assertNull(read(repo, null)); assertNull(read(repo, server = "other")); assertEquals(0, requests)
        val original = owner; owner = owner.copy(profileToken = "new")
        assertNull(read(repo, original)); assertEquals(0, requests)
        hook = { owner = owner.copy(credentialEpoch = owner.credentialEpoch + 1) }
        assertNull(read(repo)); assertEquals(1, requests)
        hook = { current = false }; assertNull(read(repo)); assertEquals(2, requests)
    } }
}
