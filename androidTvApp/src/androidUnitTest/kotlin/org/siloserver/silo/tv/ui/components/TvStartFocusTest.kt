package org.siloserver.silo.tv.ui.components

import android.app.Application
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpStatusCode
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import org.koin.compose.KoinIsolatedContext
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.domain.settings.CatalogLanguageRevision
import org.siloserver.silo.model.feature.MetadataAiFeatureStore
import org.siloserver.silo.model.section.ResolvedSection
import org.siloserver.silo.model.section.SectionItem
import org.siloserver.silo.network.api.CatalogApi
import org.siloserver.silo.network.api.MetadataAiApi
import org.siloserver.silo.repository.CatalogRepository
import org.siloserver.silo.repository.MetadataAiRepository
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Where the focus starts on Home while its rows still come in. The On now row answers last and goes on top. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w960dp-h540dp-land-television")
class TvStartFocusTest {
    @get:Rule(order = 0)
    val keysNotTouch = object : ExternalResource() {
        override fun before() = InstrumentationRegistry.getInstrumentation().setInTouchMode(false)
    }

    @get:Rule(order = 1)
    val rule = createComposeRule()

    private val client = HttpClient(MockEngine { respondError(HttpStatusCode.NotFound) })
    private val library = listOf(row("continue"), row("movies"), row("series"))
    private var start by mutableIntStateOf(0)
    private var rows by mutableStateOf(library)
    private var pending by mutableStateOf(true)
    private var moved = false
    private var focused = "nothing"
    private val menu = FocusRequester()

    @Before
    fun setUp() {
        // The hero asks for translations of descriptions. These titles have none.
        val noTranslations = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(MetadataAiApi::class.java)) { _, method, _ ->
            error("unexpected ${method.name}")
        } as MetadataAiApi
        val koin = koinApplication {
            modules(module {
                single { CatalogRepository(CatalogApi(client)) }
                single { MetadataAiRepository(noTranslations) }
                single { MetadataAiFeatureStore(get()) }
                single { CatalogLanguageRevision() }
            })
        }
        rule.mainClock.autoAdvance = false
        rule.setContent {
            KoinIsolatedContext(koin) { key(start) { Column {
                Box(Modifier.size(40.dp).onFocusChanged { if (it.isFocused) focused = "menu" }.focusRequester(menu).focusable())
                TvSkylineSectionFeed(
                    sections = rows,
                    onItemClick = {},
                    surfaceKey = "home",
                    firstRowPending = pending,
                    viewerMoved = { moved },
                    priorityDetailPrefetchTargetForSection = { _, _ -> null },
                    cardActions = { _, _ -> TvMediaCardActions() },
                    customCardForSection = { section, _ ->
                        { _, modifier ->
                            Box(modifier.size(80.dp).onFocusChanged { if (it.isFocused) focused = section.id }.focusable())
                        }
                    },
                )
            } } }
        }
        rule.runOnUiThread { menu.requestFocus() }
        assertEquals("menu", focused)
    }

    @After
    fun tearDown() = client.close()

    @Test
    fun startsOnTheOnNowRowWheneverItComesIn() {
        after(1_000)
        assertEquals("menu", focused)
        onNowArrives()
        after(1_000)
        assertEquals("on-now", focused)
    }

    /** Its arrival isn't announced here: the server said too late that this profile has one. */
    @Test
    fun aRowThatReplacesTheFirstDoesNotTakeTheRequestWithIt() {
        for (gap in 0L..240L step 16) {
            change {
                start++
                rows = library
                pending = false
            }
            after(32)
            rule.runOnUiThread { menu.requestFocus() }
            assertEquals("menu", focused)
            after(gap)
            onNowArrives()
            after(1_000)
            assertTrue(focused in setOf("on-now", "continue"), "row in after $gap ms, focus on $focused")
        }
    }

    @Test
    fun aSlowOnNowRowDoesNotHoldTheFocusBackOrTakeIt() {
        after(3_000)
        assertEquals("continue", focused)
        onNowArrives()
        after(1_000)
        assertEquals("continue", focused)
    }

    @Test
    fun leavesAViewerWhoHasMovedAlone() {
        after(500)
        moved = true
        onNowArrives()
        after(3_000)
        assertEquals("menu", focused)
    }

    private fun onNowArrives() = change {
        rows = listOf(row("on-now")) + library
        pending = false
    }

    /** With the clock stopped, nothing else tells the screen. */
    private fun change(block: () -> Unit) = rule.runOnUiThread {
        block()
        Snapshot.sendApplyNotifications()
    }

    private fun after(ms: Long) = rule.mainClock.advanceTimeBy(ms)

    private fun row(id: String) = ResolvedSection(id, "recent", id, items = List(3) { SectionItem("$id-$it", "movie", "$id $it") })
}
