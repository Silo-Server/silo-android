package org.siloserver.silo.tv.ui.screens.detail

import android.app.Application
import android.view.KeyEvent
import android.view.View
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.api.CollectionApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.repository.CollectionRepository

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TvCollectionPickerTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val writes = CopyOnWriteArrayList<String>()
    private val addLands = CompletableDeferred<Unit>()
    @Volatile private var inCollection = false

    private val client = HttpClient(
        MockEngine { request ->
            val body = when (request.url.encodedPath) {
                "/api/v2/collections/capabilities" -> """{"allowed":true,"contains_item":true}"""
                "/api/v2/collections" -> """{"items":[{"id":"mine","name":"Films","contains":$inCollection}]}"""
                "/api/v2/collections/mine/items/movie1" -> {
                    writes += request.method.value
                    if (request.method.value == "PUT") addLands.await()
                    inCollection = request.method.value == "PUT"
                    ""
                }
                else -> error("Unexpected path ${request.url.encodedPath}")
            }
            respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        },
    ) {
        install(ContentNegotiation) { json(SiloJson) }
    }

    private val tokens = object : TokenManager by TokenManagerImpl() {
        override suspend fun snapshotCurrentScope() =
            AuthScopeSnapshot("server", "viewer", "https://example.invalid", "proof")
    }

    @Before
    fun setUp() {
        startKoin {
            modules(module { single { CollectionRepository(CollectionApi(client, ApiV2Gate.Unrestricted, tokens)) } })
        }
    }

    @After
    fun tearDown() {
        scope.cancel()
        client.close()
        stopKoin()
    }

    @Test
    fun reopeningDuringASlowAddShowsHowItEnded() {
        composeRule.setContent {
            val open = rememberTvCollectionPicker("movie1", scope, onChanged = {})
            Box(Modifier.size(40.dp).testTag("more").clickable(onClick = open))
        }
        openPicker()
        pressRow()
        waitFor { writes.toList() == listOf("PUT") }

        // Back while the server is still working on it, then open the picker again.
        pressBack()
        waitFor { composeRule.onAllNodesWithText("Films").fetchSemanticsNodes().isEmpty() }
        openPicker()

        addLands.complete(Unit)
        waitFor { composeRule.onAllNodes(hasText("Films") and isSelected()).fetchSemanticsNodes().isNotEmpty() }
        // The title is in the collection now, so the next press takes it out.
        pressRow()
        waitFor { writes.size == 2 }
        assertEquals(listOf("PUT", "DELETE"), writes.toList())
    }

    private fun openPicker() {
        composeRule.onNodeWithTag("more").performSemanticsAction(SemanticsActions.OnClick)
        waitFor { composeRule.onAllNodesWithText("Films").fetchSemanticsNodes().isNotEmpty() }
    }

    private fun pressRow() {
        composeRule.onNodeWithText("Films").performSemanticsAction(SemanticsActions.OnClick)
    }

    private fun pressBack() {
        val row = composeRule.onNodeWithText("Films").fetchSemanticsNode()
        composeRule.runOnUiThread {
            val popup = (row.root as ViewRootForTest).view.parent as View
            for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                popup.dispatchKeyEvent(KeyEvent(action, KeyEvent.KEYCODE_BACK))
            }
        }
    }

    /** Lets the main thread run too: the picker's work is posted to it. */
    private fun waitFor(condition: () -> Boolean) = composeRule.waitUntil(10_000) {
        composeRule.waitForIdle()
        condition()
    }
}
