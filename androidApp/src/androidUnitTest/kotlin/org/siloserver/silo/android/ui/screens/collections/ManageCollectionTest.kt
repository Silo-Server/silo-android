package org.siloserver.silo.android.ui.screens.collections

import androidx.lifecycle.SavedStateHandle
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
import org.siloserver.silo.network.api.SectionApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.repository.CollectionRepository
import org.siloserver.silo.repository.SectionRepository
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ManageCollectionTest {
    @Test
    fun onlyTheCreatorCanManageACollection() {
        manageTest(Server(creator = "viewer")) { assertTrue(it.uiState.value.canManage) }
        manageTest(Server(creator = "sibling")) { viewModel ->
            assertFalse(viewModel.uiState.value.canManage)
            viewModel.openDialog(CollectionDialog.Delete)
            assertNull(viewModel.uiState.value.dialog)
        }
    }

    @Test
    fun renameSendsOnlyTheTrimmedNameWithTheVersionItRead() {
        val server = Server()
        manageTest(server) { viewModel ->
            viewModel.openDialog(CollectionDialog.Rename)
            await(viewModel) { it.editorReady }
            assertEquals("Films", viewModel.uiState.value.draftName)
            viewModel.setDraftName("  Rainy days ")
            viewModel.rename()
            await(viewModel) { it.dialog == null }

            assertEquals("Rainy days", viewModel.uiState.value.title)
            assertEquals(listOf("PATCH \"1\" {\"name\":\"Rainy days\"}"), server.writes)
        }
    }

    @Test
    fun aConflictKeepsTheTypedNameAndNeedsAFreshRead() {
        val server = Server()
        manageTest(server) { viewModel ->
            viewModel.openDialog(CollectionDialog.Rename)
            await(viewModel) { it.editorReady }
            server.version = 2
            viewModel.setDraftName("Rainy days")
            viewModel.rename()
            await(viewModel) { it.dialogError != null }
            assertFalse(viewModel.uiState.value.editorReady)
            assertEquals("Rainy days", viewModel.uiState.value.draftName)
            viewModel.rename()
            assertEquals(1, server.writes.size)

            viewModel.loadEditor()
            await(viewModel) { it.editorReady }
            viewModel.rename()
            await(viewModel) { it.dialog == null }
            assertEquals("Rainy days", viewModel.uiState.value.title)
            assertEquals("PATCH \"2\" {\"name\":\"Rainy days\"}", server.writes.last())
        }
    }

    @Test
    fun aRenameWhoseResponseWasLostIsNotSentTwice() {
        val server = Server()
        manageTest(server) { viewModel ->
            viewModel.openDialog(CollectionDialog.Rename)
            await(viewModel) { it.editorReady }
            server.loseResponse = true
            viewModel.setDraftName("Rainy days")
            viewModel.rename()
            await(viewModel) { it.dialogError != null }

            viewModel.loadEditor()
            await(viewModel) { it.editorReady }
            viewModel.rename()
            await(viewModel) { it.dialog == null }
            assertEquals("Rainy days", viewModel.uiState.value.title)
            assertEquals(1, server.writes.size)
        }
    }

    @Test
    fun deleteLeavesThePageOnlyAfterTheServerDeletes() {
        val server = Server()
        manageTest(server) { viewModel ->
            viewModel.openDialog(CollectionDialog.Delete)
            await(viewModel) { it.editorReady }
            server.refuse = true
            viewModel.deleteCollection()
            await(viewModel) { it.dialogError != null }
            assertFalse(viewModel.uiState.value.deleted)
            assertEquals(CollectionDialog.Delete, viewModel.uiState.value.dialog)

            server.refuse = false
            viewModel.deleteCollection()
            await(viewModel) { it.deleted }
            assertNull(viewModel.uiState.value.dialog)
        }
    }

    @Test
    fun aCollectionDeletedElsewhereCountsAsDeleted() {
        val server = Server()
        manageTest(server) { viewModel ->
            server.gone = true
            viewModel.openDialog(CollectionDialog.Rename)
            await(viewModel) { it.dialogError != null }
            assertFalse(viewModel.uiState.value.deleted)
            viewModel.closeDialog()

            viewModel.openDialog(CollectionDialog.Delete)
            await(viewModel) { it.deleted }
            assertTrue(server.writes.isEmpty())
        }
    }

    @Test
    fun refreshFindsTheOwnerWhenTheFirstReadFailed() {
        val server = Server().apply { listFails = true }
        manageTest(server) { viewModel ->
            assertFalse(viewModel.uiState.value.canManage)
            server.listFails = false
            viewModel.refresh()
            await(viewModel) { !it.isRefreshing }
            assertTrue(viewModel.uiState.value.canManage)
            assertEquals("Films", viewModel.uiState.value.title)
        }
    }

    @Test
    fun savingAnUntouchedNameKeepsARenameMadeElsewhere() {
        val server = Server()
        manageTest(server) { viewModel ->
            server.name = "Family"
            server.version = 2
            viewModel.openDialog(CollectionDialog.Rename)
            await(viewModel) { it.editorReady }
            assertEquals("Family", viewModel.uiState.value.draftName)
            viewModel.rename()
            await(viewModel) { it.dialog == null }
            assertEquals("Family", viewModel.uiState.value.title)
            assertTrue(server.writes.isEmpty())
        }
    }

    @Test
    fun renamingACollectionDeletedMeanwhileLeavesThePage() {
        val server = Server()
        manageTest(server) { viewModel ->
            viewModel.openDialog(CollectionDialog.Rename)
            await(viewModel) { it.editorReady }
            server.gone = true
            viewModel.setDraftName("Rainy days")
            viewModel.rename()
            await(viewModel) { it.deleted }
            assertNull(viewModel.uiState.value.dialog)
        }
    }

    /** One collection on a server that checks If-Match, as the v2 routes do. */
    private class Server(val creator: String = "viewer") {
        var name = "Films"
        var version = 1
        var gone = false
        var refuse = false
        var loseResponse = false
        var listFails = false
        val writes = mutableListOf<String>()

        fun json() = """{"id":"mine","name":"$name","creator_profile_id":"$creator","profile_id":"$creator","is_shared":${creator != "viewer"}}"""

        val client = HttpClient(
            MockEngine { request ->
                val headers = headersOf(
                    HttpHeaders.ContentType to listOf("application/json"),
                    HttpHeaders.ETag to listOf("\"$version\""),
                )
                val path = request.url.encodedPath
                when {
                    path == "/api/v2/collections" && listFails ->
                        respond("""{"title":"Unavailable","status":503}""", HttpStatusCode.ServiceUnavailable, headers)
                    path == "/api/v2/collections" -> respond("""{"items":[${json()}]}""", headers = headers)
                    path == "/api/v2/catalog" ->
                        respond("""{"items":[],"page":{"has_more":false,"next_cursor":null},"total":0}""", headers = headers)
                    gone -> respond("""{"title":"Not found","status":404}""", HttpStatusCode.NotFound, headers)
                    request.method == HttpMethod.Get -> respond(json(), headers = headers)
                    else -> {
                        val match = request.headers[HttpHeaders.IfMatch]
                        val body = request.body.toByteArray().decodeToString()
                        writes += "${request.method.value} $match $body".trim()
                        when {
                            refuse -> respond("""{"title":"Forbidden","status":403}""", HttpStatusCode.Forbidden, headers)
                            match != "\"$version\"" ->
                                respond("""{"title":"Changed","status":412}""", HttpStatusCode.PreconditionFailed, headers)
                            request.method == HttpMethod.Delete -> {
                                gone = true
                                respond("", HttpStatusCode.NoContent)
                            }
                            else -> {
                                name = assertNotNull(Regex("\"name\":\"([^\"]*)\"").find(body)).groupValues[1]
                                version++
                                if (loseResponse) {
                                    loseResponse = false
                                    throw IOException("lost")
                                }
                                respond(json(), headers = headers)
                            }
                        }
                    }
                }
            },
        ) {
            install(ContentNegotiation) { json(SiloJson) }
        }
    }

    private fun manageTest(server: Server, block: suspend (CollectionDetailViewModel) -> Unit) = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val tokens = object : TokenManager by TokenManagerImpl() {
                override suspend fun snapshotCurrentScope() =
                    AuthScopeSnapshot("server", "viewer", "https://example.invalid", "proof")
            }
            val viewModel = CollectionDetailViewModel(
                CollectionRepository(CollectionApi(server.client, ApiV2Gate.Unrestricted, tokens)),
                SectionRepository(SectionApi(server.client)),
                SavedStateHandle(),
            )
            store.put("detail", viewModel)
            viewModel.initialize("mine")
            await(viewModel) { !it.isLoading && (it.title != null || server.listFails) }
            block(viewModel)
        } finally {
            store.clear()
            server.client.close()
            Dispatchers.resetMain()
        }
    }

    private suspend fun await(viewModel: CollectionDetailViewModel, predicate: (CollectionDetailUiState) -> Boolean) {
        withContext(Dispatchers.IO) {
            withTimeout(10_000) {
                while (!predicate(viewModel.uiState.value)) delay(10)
            }
        }
    }
}
