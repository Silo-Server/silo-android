package org.siloserver.silo.tv.ui.screens.library

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.compose.KoinIsolatedContext
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.domain.MediaActionsCoordinator
import org.siloserver.silo.model.feature.ShuffleFeatureStore
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.api.CatalogApi
import org.siloserver.silo.network.api.PersonalDataApi
import org.siloserver.silo.network.api.SectionApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.network.apiv2.ShufflesV2Api
import org.siloserver.silo.repository.CatalogRepository
import org.siloserver.silo.repository.PersonalDataRepository
import org.siloserver.silo.repository.SectionRepository
import org.siloserver.silo.tv.ui.theme.SiloTvTheme
import kotlin.test.assertEquals

/** Drives the page with the D-pad; Select shows which title holds focus. */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w960dp-h540dp-land-television-xhdpi")
class TvLibraryCollectionReturnFocusTest {
    @get:Rule
    val rule = createComposeRule()

    private val client = HttpClient(
        MockEngine { request ->
            val body = if (request.url.encodedPath == "/api/v2/catalog") {
                val items = (1..30).filterNot { it == removed }.joinToString { """{"content_id":"m$it","type":"movie","title":"Movie $it"}""" }
                """{"items":[$items],"page":{"has_more":false,"next_cursor":null},"total":30,"total_exact":true,"window_cursor":"window"}"""
            } else {
                "{}"
            }
            respond(body, headers = headersOf(HttpHeaders.ContentType, "application/json"))
        },
    ) { install(ContentNegotiation) { json(SiloJson) } }

    private var removed: Int? = null
    private var viewModel by mutableStateOf(newViewModel())
    private var pageOpen by mutableStateOf(true)
    private val opened = mutableListOf<String>()

    // Kept out of the global context, which other tests in this process start and stop.
    private val koin = koinApplication {
        modules(
            module {
                single { ShuffleFeatureStore(ShufflesV2Api(client, TokenManagerImpl(), ApiV2Gate.Unrestricted)) }
                single { MediaActionsCoordinator(PersonalDataRepository(PersonalDataApi(client))) }
            },
        )
    }

    @After
    fun tearDown() {
        koin.close()
        client.close()
    }

    @Test
    fun firstVisitStartsOnTheFirstTitleBelowTheHeader() {
        openCollection()

        rule.onNodeWithText("Classics").assertIsDisplayed()
        select()

        assertEquals(listOf("m1"), opened)
    }

    @Test
    fun backReturnsToATitleFurtherDown() {
        openCollection()
        press(Key.DirectionDown, times = 2)
        press(Key.DirectionRight, times = 2)
        select()
        val top = topOf("Movie 15")
        leaveAndComeBack()

        assertEquals(top, topOf("Movie 15"))
        select()
        assertEquals(listOf("m15", "m15"), opened)
    }

    @Test
    fun backToTheFirstRowKeepsTheHeaderInView() {
        openCollection()
        press(Key.DirectionRight, times = 2)
        select()
        leaveAndComeBack()

        rule.onNodeWithText("Classics").assertIsDisplayed()
        select()
        assertEquals(listOf("m3", "m3"), opened)
    }

    @Test
    fun backLandsOnTheNextTitleWhenTheOpenedOneIsGone() {
        openCollection()
        press(Key.DirectionDown, times = 2)
        press(Key.DirectionRight, times = 2)
        select()
        // The page reads its list once, so it only sees a removal when Android rebuilds it.
        removed = 15
        leaveAndComeBack { viewModel = newViewModel() }

        select()
        press(Key.DirectionLeft)
        select()
        assertEquals(listOf("m15", "m16", "m14"), opened)
    }

    private fun newViewModel() = TvLibraryCollectionDetailViewModel(
        SectionRepository(SectionApi(client)),
        CatalogRepository(CatalogApi(client)),
        libraryId = 7,
        collectionId = "c1",
        title = "Classics",
    )

    private fun openCollection() {
        rule.setContent {
            // Saves the page's state while a title is open, as the navigation host does.
            val screens = rememberSaveableStateHolder()
            KoinIsolatedContext(koin) {
                SiloTvTheme {
                    if (pageOpen) {
                        screens.SaveableStateProvider("collection") {
                            TvLibraryCollectionDetailScreen(
                                libraryId = 7,
                                collectionId = "c1",
                                title = "Classics",
                                libraryType = "movies",
                                onItemClick = { opened += it },
                                onBack = {},
                                viewModel = viewModel,
                            )
                        }
                    }
                }
            }
        }
        awaitFocus()
    }

    private fun leaveAndComeBack(whileAway: () -> Unit = {}) {
        pageOpen = false
        rule.waitForIdle()
        whileAway()
        pageOpen = true
        awaitFocus()
    }

    private fun awaitFocus() {
        rule.waitUntil(10_000) { rule.onAllNodesWithText("Movie", substring = true).fetchSemanticsNodes().isNotEmpty() }
        // Past every settle delay and focus retry.
        rule.mainClock.advanceTimeBy(3_000)
        rule.waitForIdle()
        rule.onNode(isFocused()).assertExists()
    }

    private fun topOf(title: String) = rule.onNodeWithText(title).fetchSemanticsNode().boundsInRoot.top

    private fun select() = press(Key.DirectionCenter)

    private fun press(key: Key, times: Int = 1) = repeat(times) {
        rule.onRoot().performKeyInput { pressKey(key) }
        rule.waitForIdle()
    }
}
