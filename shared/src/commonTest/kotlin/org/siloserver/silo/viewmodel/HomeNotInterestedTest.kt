package org.siloserver.silo.viewmodel

import androidx.lifecycle.ViewModelStore
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.siloserver.silo.domain.MediaActionsCoordinator
import org.siloserver.silo.model.section.ResolvedSection
import org.siloserver.silo.model.section.SectionItem
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.DefaultIdentityTransitionBarrier
import org.siloserver.silo.network.DurableLoginAuthority
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.api.PersonalDataApi
import org.siloserver.silo.network.api.SectionApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.network.apiv2.HomeSectionsV2Api
import org.siloserver.silo.repository.PersonalDataRepository
import org.siloserver.silo.repository.SectionRepository
import org.siloserver.silo.repository.port.MembershipPort
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Home after a Not interested mark: web `NOT_INTERESTED_HIDING_SECTION_TYPES`, server `sections.HidesNotInterested`. */
@OptIn(ExperimentalCoroutinesApi::class)
class HomeNotInterestedTest {
    private fun row(id: String, type: String, vararg ids: String, total: Int = ids.size, limit: Int = 0) = ResolvedSection(
        id = id, sectionType = type, title = id, itemLimit = limit, totalCount = total,
        items = ids.map { SectionItem(contentId = it, type = "movie", title = it) },
    )

    @Test fun markedTitleLeavesOnlyTheRowsTheServerFilters() {
        val sections = listOf(
            row("cw", "continue_watching", "a", "b"),
            row("recent", "recently_added", "a"),
            row("gems", "hidden_gems", "a", "c"),
            row("recs", "recommended_for_you", "a"),
            row("trending", "trending_on_server", "c", "a", total = 40, limit = 2),
        )
        val after = sections.removingNotInterested("a")
        assertEquals(listOf("cw", "recent", "gems", "trending"), after.map { it.id })
        assertEquals(listOf("a", "b"), after.single { it.id == "cw" }.items.map { it.contentId })
        assertEquals(listOf("a"), after.single { it.id == "recent" }.items.map { it.contentId })
        assertEquals(listOf("c"), after.single { it.id == "gems" }.items.map { it.contentId })
        assertEquals(1, after.single { it.id == "gems" }.totalCount)
        // A row cut at its limit keeps counting the titles it could not show.
        assertEquals(39, after.single { it.id == "trending" }.totalCount)
        assertEquals(sections, sections.removingNotInterested("absent"))
    }

    @Test fun confirmedMarkDropsTheCardAtOnceThenHomeReadsAgain() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val owner = AuthScopeSnapshot("server", "profile", "https://silo.test", "pin", identityGeneration = 1)
        val tokens = object : TokenManager by TokenManagerImpl() { override suspend fun snapshotCurrentScope() = owner }
        var reads = 0
        var markedOnServer = false
        val reread = CompletableDeferred<Unit>()
        val client = HttpClient(MockEngine(MockEngineConfig().apply {
            this.dispatcher = dispatcher
            addHandler { request ->
                assertEquals("/api/v2/home/sections", request.url.encodedPath)
                reads++
                if (reads > 1) reread.await()
                val state = """{"played":false,"is_favorite":false,"in_watchlist":false,"not_interested":$markedOnServer}"""
                val card = """{"content_id":"movie:a","type":"movie","title":"A","user_state":$state}"""
                val gems = if (markedOnServer) "" else """,{"id":"gems","section_type":"hidden_gems","title":"Gems","items":[$card]}"""
                respond(
                    """{"sections":[{"id":"recent","section_type":"recently_added","title":"Recent","items":[$card]}$gems]}""",
                    HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"),
                )
            }
        })) { install(ContentNegotiation) { json(SiloJson) } }
        val port = AcknowledgingPort(onSend = { markedOnServer = true })
        val store = ViewModelStore()
        try {
            val repository = SectionRepository(SectionApi(client, home = HomeSectionsV2Api(client, tokens, ApiV2Gate.Unrestricted, decodeDispatcher = dispatcher)))
            val personal = PersonalDataRepository(PersonalDataApi(client), identityTransitions = DefaultIdentityTransitionBarrier(), membershipPort = port)
            val vm = HomeViewModel(repository, MediaActionsCoordinator(personal))
            store.put("home", vm)
            runCurrent()
            assertEquals(listOf("recent", "gems"), vm.uiState.value.sections.map { it.id })
            assertEquals(1, reads)

            vm.toggleNotInterested("movie:a", true)
            runCurrent()

            assertEquals(MembershipPort.Kind.NOT_INTERESTED, port.sent.single().kind)
            assertTrue(port.sent.single().present)
            // Before the re-read answers, Recently Added keeps the title, now
            // marked, and the discovery row lost it.
            assertEquals(2, reads)
            var sections = vm.uiState.value.sections
            assertEquals(listOf("recent"), sections.map { it.id })
            assertEquals(true, sections.single().items.single().userState?.notInterested)

            reread.complete(Unit)
            runCurrent()
            sections = vm.uiState.value.sections
            assertEquals(listOf("recent"), sections.map { it.id })
            assertEquals(true, sections.single().items.single().userState?.notInterested)
            assertEquals(2, reads)
        } finally {
            store.clear(); client.close(); Dispatchers.resetMain()
        }
    }

    private class AcknowledgingPort(private val onSend: () -> Unit) : MembershipPort {
        private val authority = DurableLoginAuthority("login", AuthScopeSnapshot("s", "p", "https://example.invalid", null))
        val sent = mutableListOf<MembershipPort.Command>()
        override suspend fun captureAuthority() = authority
        override suspend fun record(authority: DurableLoginAuthority, itemId: String, kind: MembershipPort.Kind, present: Boolean) =
            MembershipPort.Command(sent.size + 1L, authority, itemId, kind, present)
        override suspend fun send(command: MembershipPort.Command): MembershipPort.Completion {
            sent += command
            onSend()
            return MembershipPort.Completion(MembershipPort.Disposition.ACKNOWLEDGED, true)
        }
        override suspend fun reconcile(command: MembershipPort.Command) = MembershipPort.Completion(MembershipPort.Disposition.RECONCILED, true)
        override suspend fun read(authority: DurableLoginAuthority, itemId: String, kind: MembershipPort.Kind): ApiResult<Boolean> = ApiResult.Success(false)
        override suspend fun pending(authority: DurableLoginAuthority, limit: Int) = emptyList<MembershipPort.Command>()
        override suspend fun hasLegacyQuarantine() = false
        override suspend fun dispatch(limit: Int) = emptyList<MembershipPort.Completion>()
        override suspend fun readyCount() = 0
        override suspend fun projection(authority: DurableLoginAuthority, itemId: String, kind: MembershipPort.Kind): MembershipPort.Projection? = null
    }
}
