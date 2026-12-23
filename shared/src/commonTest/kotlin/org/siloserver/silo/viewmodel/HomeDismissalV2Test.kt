package org.siloserver.silo.viewmodel

import org.siloserver.silo.network.apiv2.ApiV2Gate

import androidx.lifecycle.ViewModelStore
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.*
import io.ktor.http.content.TextContent
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.siloserver.silo.domain.MediaActionsCoordinator
import org.siloserver.silo.network.*
import org.siloserver.silo.network.api.*
import org.siloserver.silo.network.apiv2.HomeSectionsV2Api
import org.siloserver.silo.repository.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class HomeDismissalV2Test {
    @Test fun serverFailureKeepsCard() = scenario("failure")
    @Test fun changedPinBeforeDispatchSendsNothing() = scenario("before")

    private fun scenario(stage: String) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        var owner = AuthScopeSnapshot("server", "profile", "https://silo.test", "pin", identityGeneration = 1)
        val original = owner
        val tokens = object : TokenManager by TokenManagerImpl() { override suspend fun snapshotCurrentScope() = owner }
        val stamp = "2026-09-06T01:02:03.456Z"
        var sends = 0
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val client = HttpClient(MockEngine(MockEngineConfig().apply {
            this.dispatcher = dispatcher
            addHandler { request ->
                if (request.method == HttpMethod.Put) {
                    sends++
                    assertEquals("/api/v2/home/dismissals/continue_watching/movie%2Fa", request.url.encodedPath)
                    assertEquals(original, request.attributes[AuthScopeAttributeKey])
                    assertTrue(request.attributes[RequireSiloAuthAttributeKey])
                    val body = SiloJson.parseToJsonElement((request.body as TextContent).text).jsonObject
                    assertEquals(setOf("progress_updated_at"), body.keys)
                    assertEquals(stamp, body.values.single().jsonPrimitive.content)
                    entered.complete(Unit); release.await()
                    respond("{}", HttpStatusCode.ServiceUnavailable, headersOf(HttpHeaders.ContentType, "application/json"))
                } else {
                    assertEquals("/api/v2/home/sections", request.url.encodedPath)
                    val item = """{"content_id":"movie/a","type":"episode","title":"Original","series_id":"series:a","progress_updated_at":"$stamp"}"""
                    respond("""{"sections":[{"id":"row","section_type":"continue_watching","title":"Row","items":[$item]}]}""",
                        HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                }
            }
        })) { install(ContentNegotiation) { json(SiloJson) } }
        val store = ViewModelStore()
        try {
            val repository = SectionRepository(SectionApi(client, home = HomeSectionsV2Api(client, tokens, ApiV2Gate.Unrestricted, decodeDispatcher = dispatcher)))
            val vm = HomeViewModel(repository, MediaActionsCoordinator(PersonalDataRepository(PersonalDataApi(client))))
            store.put("home", vm)
            runCurrent()
            val card = vm.uiState.value.sections.single().items.single()
            repeat(2) { vm.dismissFromHome(card) }
            if (stage == "before") owner = original.copy(profileToken = "new")
            runCurrent()
            if (stage == "before") {
                assertEquals(0, sends)
            } else {
                entered.await()
                assertEquals(1, sends)
                release.complete(Unit); runCurrent()
                assertEquals(listOf(card), vm.uiState.value.sections.single().items)
            }
        } finally { store.clear(); client.close(); Dispatchers.resetMain() }
    }
}
