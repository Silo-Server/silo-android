package org.siloserver.silo.android.ui.screens.collections

import androidx.lifecycle.ViewModelStore
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.io.IOException
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.api.CollectionApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.repository.CollectionRepository
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class NewCollectionTest {
    @Test
    fun aCreateWhoseResponseWasLostIsNotSentTwice() {
        val server = Server().apply { loseResponse = true }
        createTest(server) { viewModel ->
            viewModel.setName(" Rainy days ")
            viewModel.create()
            await(viewModel) { it.error != null }
            viewModel.create()
            assertEquals(1, server.writes.size)

            viewModel.load()
            await(viewModel) { !it.open }
            assertEquals(1, viewModel.uiState.value.created)
            assertEquals(listOf("""{"name":"Rainy days","collection_type":"manual"}"""), server.writes)
        }
    }

    @Test
    fun aCreateThatNeverArrivedCanBeSentAgain() {
        // The profile already has one with this name, so the name alone can't prove it was made.
        val server = Server().apply { dropRequest = true; names += "Rainy days" }
        createTest(server) { viewModel ->
            viewModel.setName("Rainy days")
            viewModel.create()
            await(viewModel) { it.error != null }
            viewModel.load()
            await(viewModel) { it.ready }
            assertTrue(viewModel.uiState.value.open)
            assertEquals("Rainy days", viewModel.uiState.value.name)

            viewModel.create()
            await(viewModel) { !it.open }
            assertEquals(listOf("Rainy days", "Rainy days"), server.names)
        }
    }

    @Test
    fun switchingProfileNeverCreatesForTheOtherOne() {
        val server = Server()
        createTest(server) { viewModel ->
            server.profile = "sibling"
            viewModel.setName("Rainy days")
            viewModel.create()
            await(viewModel) { it.error != null }
            assertFalse(viewModel.uiState.value.isSaving)
            assertTrue(server.writes.isEmpty())

            // The old profile's list can't be used again. Retry reads the new one's.
            assertFalse(viewModel.uiState.value.ready)
            viewModel.load()
            await(viewModel) { it.ready }
            viewModel.create()
            await(viewModel) { !it.open }
            assertEquals(1, server.writes.size)
        }
    }

    @Test
    fun cancellingAfterALostResponseStillReloadsTheList() {
        val server = Server().apply { loseResponse = true }
        createTest(server) { viewModel ->
            viewModel.setName("Rainy days")
            viewModel.create()
            await(viewModel) { it.error != null }
            viewModel.close()
            assertFalse(viewModel.uiState.value.open)
            assertEquals(1, viewModel.uiState.value.created)

            viewModel.open()
            await(viewModel) { it.ready }
            viewModel.close()
            assertEquals(1, viewModel.uiState.value.created)
        }
    }

    private class Server {
        var profile = "viewer"
        var loseResponse = false
        var dropRequest = false
        val names = mutableListOf<String>()
        val writes = mutableListOf<String>()

        private fun json(index: Int) =
            """{"id":"c$index","name":"${names[index]}","collection_type":"manual","creator_profile_id":"$profile","profile_id":"$profile"}"""

        val client = HttpClient(
            MockEngine { request ->
                val headers = headersOf(HttpHeaders.ContentType, "application/json")
                when {
                    request.url.encodedPath == "/api/v2/collections/capabilities" ->
                        respond("""{"allowed":true,"state":"available"}""", headers = headers)
                    request.method == HttpMethod.Post -> {
                        val body = request.body.toByteArray().decodeToString()
                        writes += body
                        if (dropRequest) {
                            dropRequest = false
                            throw IOException("offline")
                        }
                        names += Regex("\"name\":\"([^\"]*)\"").find(body)!!.groupValues[1]
                        if (loseResponse) {
                            loseResponse = false
                            throw IOException("lost")
                        }
                        respond(json(names.lastIndex), HttpStatusCode.Created, headers)
                    }
                    else -> respond("""{"items":[${names.indices.joinToString { json(it) }}]}""", headers = headers)
                }
            },
        ) {
            install(ContentNegotiation) { json(SiloJson) }
        }
    }

    private fun createTest(server: Server, block: suspend (NewCollectionViewModel) -> Unit) = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val tokens = object : TokenManager by TokenManagerImpl() {
                override suspend fun snapshotCurrentScope() =
                    AuthScopeSnapshot("server", server.profile, "https://example.invalid", "proof")
            }
            val viewModel = NewCollectionViewModel(
                CollectionRepository(CollectionApi(server.client, ApiV2Gate.Unrestricted, tokens)),
            )
            store.put("new", viewModel)
            viewModel.open()
            await(viewModel) { it.ready }
            block(viewModel)
        } finally {
            store.clear()
            server.client.close()
            Dispatchers.resetMain()
        }
    }

    private suspend fun await(viewModel: NewCollectionViewModel, predicate: (NewCollectionUiState) -> Boolean) {
        withContext(Dispatchers.IO) {
            withTimeout(10_000) {
                while (!predicate(viewModel.uiState.value)) delay(10)
            }
        }
    }
}
