package org.siloserver.silo.android.ui.screens.collections

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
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
import kotlinx.coroutines.CompletableDeferred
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

/** Creating, renaming and deleting a collection when an answer is lost or the collection changed meanwhile. */
@OptIn(ExperimentalCoroutinesApi::class)
class ManageCollectionTest {
    private val server = Server()

    @Test
    fun aRenameConflictKeepsTheTypedNameAndNeedsAFreshRead() = managing {
        openDialog(CollectionDialog.Rename)
        await { uiState.value.editorReady }
        server.version = 2
        setDraftName("  Rainy days ")
        rename()
        await { uiState.value.dialogError != null }
        rename()
        assertEquals(1, server.writes.size)

        loadEditor()
        await { uiState.value.editorReady }
        rename()
        await { uiState.value.dialog == null }
        assertEquals("Rainy days", uiState.value.title)
        assertEquals("PATCH \"2\" {\"name\":\"Rainy days\"}", server.writes.last())
    }

    @Test
    fun savingAnUntouchedNameKeepsARenameMadeElsewhere() = managing {
        server.names[0] = "Family"
        server.version = 2
        openDialog(CollectionDialog.Rename)
        await { uiState.value.editorReady }
        rename()
        await { uiState.value.dialog == null }
        assertEquals("Family", uiState.value.title)
        assertEquals(emptyList(), server.writes)
    }

    @Test
    fun aListReadBeforeARenameDoesNotBringTheOldNameBack() = managing {
        val release = CompletableDeferred<Unit>()
        server.holdList = release
        refresh()
        await { server.listHeld }
        openDialog(CollectionDialog.Rename)
        await { uiState.value.editorReady }
        setDraftName("Rainy days")
        rename()
        await { uiState.value.dialog == null }

        release.complete(Unit)
        await { !uiState.value.isRefreshing }
        assertEquals("Rainy days", uiState.value.title)
    }

    @Test
    fun aCollectionCountsAsDeletedOnlyWhenTheServerSaysSo() = managing {
        openDialog(CollectionDialog.Delete)
        await { uiState.value.editorReady }
        // A proxy answers while the server restarts.
        server.proxyDown = true
        deleteCollection()
        await { uiState.value.dialogError != null }
        assertFalse(uiState.value.deleted)

        server.proxyDown = false
        server.loseAnswer = true
        deleteCollection()
        await { uiState.value.dialogError != null && !uiState.value.editorReady }
        assertFalse(uiState.value.deleted)
        loadEditor()
        await { uiState.value.deleted }
        assertEquals(1, server.writes.size)
    }

    @Test
    fun aCreateWhoseAnswerWasLostIsNotSentTwice() = creating {
        server.loseAnswer = true
        setName(" Rainy days ")
        create()
        await { uiState.value.error != null }
        create()
        load()
        await { !uiState.value.open }
        assertEquals(1, uiState.value.created)
        assertEquals(listOf("""POST null {"name":"Rainy days","collection_type":"manual"}"""), server.writes)
    }

    @Test
    fun aCreateThatNeverArrivedCanBeSentAgain() = creating {
        // The profile already has one with this name, so the name alone can't prove it was made.
        server.dropRequest = true
        setName("Films")
        create()
        await { uiState.value.error != null }
        load()
        await { uiState.value.ready }
        create()
        await { !uiState.value.open }
        assertEquals(listOf("Films", "Films"), server.names)
    }

    /** Checks If-Match and answers a missing collection as the v2 routes do. */
    private class Server {
        val names = mutableListOf("Films")
        val writes = mutableListOf<String>()
        var version = 1
        var proxyDown = false
        var dropRequest = false
        var loseAnswer = false

        /** The next answer listing the collections waits for this after it is made. */
        var holdList: CompletableDeferred<Unit>? = null
        @Volatile var listHeld = false

        private fun json(index: Int) =
            """{"id":"c$index","name":"${names[index]}","collection_type":"manual","creator_profile_id":"viewer"}"""

        private fun problem(code: String) = """{"type":"https://siloserver.org/docs/api/v2/problems/$code","title":"","status":0}"""

        val client = HttpClient(
            MockEngine { request ->
                val headers = headersOf(
                    HttpHeaders.ContentType to listOf("application/json"),
                    HttpHeaders.ETag to listOf("\"$version\""),
                )
                val path = request.url.encodedPath
                val match = request.headers[HttpHeaders.IfMatch]
                val body = request.body.toByteArray().decodeToString()
                if (proxyDown) return@MockEngine respond("404 page not found", HttpStatusCode.NotFound)
                if (request.method != HttpMethod.Get) {
                    writes += "${request.method.value} $match $body".trim()
                    if (dropRequest) {
                        dropRequest = false
                        throw IOException("offline")
                    }
                }
                val answer = when {
                    path.endsWith("/capabilities") -> """{"allowed":true,"state":"available"}""" to HttpStatusCode.OK
                    path == "/api/v2/catalog" ->
                        """{"items":[],"page":{"has_more":false,"next_cursor":null},"total":0}""" to HttpStatusCode.OK
                    request.method == HttpMethod.Post -> {
                        names += nameIn(body)
                        json(names.lastIndex) to HttpStatusCode.Created
                    }
                    path == "/api/v2/collections" ->
                        """{"items":[${names.indices.joinToString { json(it) }}]}""" to HttpStatusCode.OK
                    names.isEmpty() -> problem("not_found") to HttpStatusCode.NotFound
                    request.method == HttpMethod.Get -> json(0) to HttpStatusCode.OK
                    match != "\"$version\"" -> problem("precondition_failed") to HttpStatusCode.PreconditionFailed
                    request.method == HttpMethod.Delete -> {
                        names.clear()
                        "" to HttpStatusCode.NoContent
                    }
                    else -> {
                        names[0] = nameIn(body)
                        json(0) to HttpStatusCode.OK
                    }
                }
                holdList?.takeIf { path == "/api/v2/collections" && request.method == HttpMethod.Get }?.let {
                    holdList = null
                    listHeld = true
                    it.await()
                }
                if (loseAnswer && request.method != HttpMethod.Get) {
                    loseAnswer = false
                    throw IOException("lost")
                }
                respond(answer.first, answer.second, headers)
            },
        ) {
            install(ContentNegotiation) { json(SiloJson) }
        }

        private fun nameIn(body: String) = Regex("\"name\":\"([^\"]*)\"").find(body)!!.groupValues[1]
    }

    private val repository = CollectionRepository(
        CollectionApi(
            server.client,
            ApiV2Gate.Unrestricted,
            object : TokenManager by TokenManagerImpl() {
                override suspend fun snapshotCurrentScope() =
                    AuthScopeSnapshot("server", "viewer", "https://example.invalid", "proof")
            },
        ),
    )

    private fun managing(block: suspend CollectionDetailViewModel.() -> Unit) =
        test({ CollectionDetailViewModel(repository, SectionRepository(SectionApi(server.client)), SavedStateHandle()) }) {
            initialize("c0")
            await { uiState.value.canManage && !uiState.value.isLoading }
            block()
        }

    private fun creating(block: suspend NewCollectionViewModel.() -> Unit) = test({ NewCollectionViewModel(repository) }) {
        open()
        await { uiState.value.ready }
        block()
    }

    private fun <T : ViewModel> test(create: () -> T, block: suspend T.() -> Unit) = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            create().also { store.put("model", it) }.block()
        } finally {
            store.clear()
            server.client.close()
            Dispatchers.resetMain()
        }
    }

    private suspend fun await(ready: () -> Boolean) = withContext(Dispatchers.IO) {
        withTimeout(10_000) { while (!ready()) delay(10) }
    }
}
