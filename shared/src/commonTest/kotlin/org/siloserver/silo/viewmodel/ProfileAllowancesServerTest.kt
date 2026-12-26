package org.siloserver.silo.viewmodel

import androidx.lifecycle.ViewModelStore
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.io.IOException
import org.siloserver.silo.model.profile.AllowedTitle
import org.siloserver.silo.model.profile.Profile
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.api.ProfileApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.repository.ProfileRepository
import kotlin.test.*

/** The allowed titles page against a server where a collection allows title b too. */
@OptIn(ExperimentalCoroutinesApi::class)
class ProfileAllowancesServerTest {
    private val allowed = mutableListOf("a", "b")
    private var pinRevision = 1
    private val sent = mutableListOf<String>()

    private fun card(id: String) = """{"content_id":"$id","type":"movie","title":"${id.uppercase()}"}"""

    private fun MockRequestHandleScope.reply(body: String) =
        respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))

    private fun MockRequestHandleScope.answer(request: HttpRequestData): HttpResponseData {
        val path = request.url.encodedPath.removePrefix("/api/v2/")
        sent += "${request.method.value} $path"
        return when {
            request.headers["X-Profile-Token"] != "pin-$pinRevision" -> respond(
                """{"type":"https://siloserver.org/docs/api/v2/problems/profile_verification_required","title":"No","status":403}""",
                HttpStatusCode.Forbidden, headersOf(HttpHeaders.ContentType, "application/problem+json"),
            )
            path == "capabilities/title-allowances" -> reply("""{"state":"available"}""")
            path == "catalog" -> reply("""{"items":[${card("x")}]}""")
            path == "catalog/items/b/title-allowances" -> {
                val state = if ("b" in allowed) "allowed" else "allowed_by_collection"
                reply("""{"items":[{"profile_id":"7","state":"within_limits"},{"profile_id":"42","state":"$state"}]}""")
            }
            request.method == HttpMethod.Delete -> {
                allowed.remove(path.substringAfter("allowed-titles/"))
                throw IOException("Connection reset")
            }
            path.endsWith("/allowed-titles") ->
                reply("""{"items":[${allowed.joinToString(",", transform = ::card)}],"page":{"has_more":false}}""")
            else -> reply("""{"items":[]}""")
        }
    }

    private fun run(block: suspend TestScope.(ProfileAllowancesViewModel, ProfileRepository) -> Unit) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val client = HttpClient(MockEngine(MockEngineConfig().apply {
            this.dispatcher = dispatcher
            addHandler { answer(it) }
        })) { install(ContentNegotiation) { json(SiloJson) } }
        val store = ViewModelStore()
        try {
            val repo = ProfileRepository(ProfileApi(client, ApiV2Gate.Unrestricted), TokenManagerImpl())
            repo.householdManagement.begin(Profile(id = "1", name = "Main", hasPin = true), profileToken = "pin-1", scope = null)
            val vm = ProfileAllowancesViewModel(repo, "42")
            store.put("allowances", vm)
            vm.checkSupport(); advanceUntilIdle()
            vm.open(); advanceUntilIdle()
            block(vm, repo)
        } finally { store.clear(); client.close(); Dispatchers.resetMain() }
    }

    @Test fun cancellingTheManagersPinTakesEverythingAway() = run { vm, repo ->
        vm.onQueryChanged("x"); advanceUntilIdle()
        val found = vm.uiState.value.matches!!.single()
        pinRevision++
        vm.allow(found); advanceUntilIdle()
        assertNotNull(repo.householdManagement.reverify.value)
        repo.householdManagement.cancelReverify(); advanceUntilIdle()
        assertNull(vm.uiState.value.matches)
        assertNull(vm.uiState.value.titles)
        assertEquals("", vm.uiState.value.query)
        assertEquals(AllowancesEntry.Hidden, vm.uiState.value.entry)
        // Nobody else's rights are tried instead.
        sent.clear()
        vm.load(); vm.allow(found); vm.onQueryChanged("x"); vm.checkSupport(); advanceUntilIdle()
        assertIs<ApiResult.Error>(repo.allowedTitles("42", null, repo.householdManagement.generation))
        assertEquals(emptyList(), sent)
        assertFalse(vm.uiState.value.isBusy)
    }

    @Test fun aRemovalWithoutAnAnswerStillSaysThatACollectionAllowsTheTitle() = run { vm, _ ->
        vm.removeTitle("b"); advanceUntilIdle()
        assertEquals(listOf("a", "b"), vm.uiState.value.titles?.map(AllowedTitle::id))
        assertEquals(setOf("b"), vm.uiState.value.throughCollection)
        // Reading it back showed that the removal was made.
        assertNull(vm.uiState.value.saveError)
    }
}
