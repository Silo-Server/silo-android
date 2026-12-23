package org.siloserver.silo.network.apiv2

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.network.*
import kotlin.coroutines.CoroutineContext
import kotlin.test.*

class HomeSectionsV2Test {
    private val owner = AuthScopeSnapshot("s", "p", "https://example.invalid", "pin", identityGeneration = 1)
    private val tokens = object : TokenManager by TokenManagerImpl() { override suspend fun snapshotCurrentScope() = owner }
    private val good = """{"sections":[{"id":"second","section_type":"continue_watching","title":"Second","items":[{"content_id":"movie:2","type":"movie","title":"Two"}]},{"id":"first","section_type":"next_up","title":"First","items":[]}]}"""
    private class RecordingDispatcher : CoroutineDispatcher() {
        var dispatches = 0
        override fun dispatch(context: CoroutineContext, block: Runnable) { dispatches++; Dispatchers.Default.dispatch(context, block) }
    }
    // With 100-item rows Home is over 1 MB; reading it on the caller's main thread stalled low-end TVs.
    @Test fun homeResponsesAreReadAndDecodedOnTheDecodeDispatcher() = runTest {
        val row = """{"id":"second","section_type":"continue_watching","title":"Second","items":[{"content_id":"movie:2","type":"movie","title":"Two"}]}"""
        val client = HttpClient(MockEngine {
            respond(if (it.url.encodedPath.endsWith("/items")) row else good, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        })
        try {
            val decode = RecordingDispatcher()
            val api = HomeSectionsV2Api(client, tokens, ApiV2Gate.Unrestricted, decodeDispatcher = decode)
            api.list(owner).getOrThrow(); val afterList = decode.dispatches; assertTrue(afterList > 0)
            assertEquals("second", api.section("second", owner).getOrThrow().section?.id); assertTrue(decode.dispatches > afterList)
        } finally { client.close() }
    }
}
