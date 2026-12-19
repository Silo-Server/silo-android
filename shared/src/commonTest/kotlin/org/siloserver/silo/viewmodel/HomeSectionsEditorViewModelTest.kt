package org.siloserver.silo.viewmodel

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
import org.siloserver.silo.model.settings.SettingKeys
import org.siloserver.silo.network.*
import org.siloserver.silo.network.api.SectionApi
import org.siloserver.silo.network.api.SettingsApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.network.apiv2.LibrarySectionItemsV2Api
import org.siloserver.silo.network.apiv2.SettingsV2Api
import org.siloserver.silo.repository.SectionRepository
import org.siloserver.silo.repository.SettingsRepository
import org.siloserver.silo.network.apiv2.ProfileSectionsV2Api
import org.siloserver.silo.repository.HomeLayoutChanges
import org.siloserver.silo.repository.LegacyHomeLayout
import org.siloserver.silo.repository.LegacyHomeLayoutStore
import org.siloserver.silo.repository.ProfileHomeLayoutRepository
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class HomeSectionsEditorViewModelTest {
    private var owner = AuthScopeSnapshot("s", "p", "https://example.invalid", "pin", identityGeneration = 1)
    private val tokens = object : TokenManager by TokenManagerImpl() {
        override suspend fun snapshotCurrentScope(): AuthScopeSnapshot = owner
    }
    private val json = headersOf(HttpHeaders.ContentType, "application/json")
    private val settings = """{"items":[
        {"id":"recent","section_type":"recently_added","title":"New this week","default_title":"Recently Added","hidden":false,"is_custom":false,"position":0},
        {"id":"continue","section_type":"continue_watching","title":"Continue Watching","default_title":"Continue Watching","hidden":false,"is_custom":false,"position":1}
    ]}"""
    private var overrides = """{"items":[
        {"id":"ov-recent","section_id":"recent","position":null,"hidden":false,"removed":false,"section_type":"","title":"New this week","featured":null,"item_limit":null,"is_user_added":false,"user_section_type":"","user_title":"","created_at":null,"updated_at":null},
        {"id":"ov-gone","section_id":"gone","position":null,"hidden":false,"removed":true,"section_type":"","title":"","featured":null,"item_limit":null,"is_user_added":false,"user_section_type":"","user_title":"","created_at":null,"updated_at":null}
    ]}"""
    private var legacy: LegacyHomeLayout? = null
    private val storeOnDevice = object : LegacyHomeLayoutStore {
        override suspend fun read(owner: AuthScopeSnapshot) = legacy
        override suspend fun retire(owner: AuthScopeSnapshot) { legacy = null }
    }
    private var flags = "{}"
    private var settingsBody = settings
    private var putStatus = HttpStatusCode.NoContent
    /** Statuses for the next PUTs in turn; [putStatus] once they run out. */
    private val putStatuses = ArrayDeque<HttpStatusCode>()
    private var putGate: CompletableDeferred<Unit>? = null
    private var settingsReads = 0
    private val overrideStatuses = ArrayDeque<HttpStatusCode>()
    private val settingsStatuses = ArrayDeque<HttpStatusCode>()
    private var settingsStatus = HttpStatusCode.OK
    /** Settings the server returns after the next PUT, stored even when the PUT's reply is an error. */
    private var settingsAfterPut: String? = null
    private val puts = mutableListOf<JsonElement>()
    private val changes = HomeLayoutChanges()
    /** Owns the editor [scenario] opens, as the Interface settings entry does on phone. */
    private val store = ViewModelStore()
    private lateinit var repository: ProfileHomeLayoutRepository
    private lateinit var sections: SectionRepository
    private lateinit var pages: SectionEditorPages
    private val requests = mutableListOf<Url>()

    // Persist accepted writes between editor actions. Scoped replacement
    // keeps overrides outside listed_ids. A legacy PUT replaces the page.
    private fun storeWrite(body: JsonObject) {
        val listed = body["listed_ids"]?.jsonArray?.toSet()
        val kept = Json.parseToJsonElement(overrides).jsonObject.getValue("items").jsonArray.filter {
            val section = it.jsonObject["section_id"]?.takeUnless { id -> id == JsonPrimitive("") }
            listed != null && (section ?: it.jsonObject["id"]) !in listed
        }
        val saved = kept + body.getValue("overrides").jsonArray
        overrides = buildJsonObject { put("items", JsonArray(saved)) }.toString()
        val rows = Json.parseToJsonElement(settingsBody).jsonObject.getValue("items").jsonArray.map { row ->
            val key = if (row.jsonObject["is_custom"] == JsonPrimitive(true)) "id" else "section_id"
            val override = saved.lastOrNull { it.jsonObject[key] == row.jsonObject["id"] }?.jsonObject
            buildJsonObject {
                row.jsonObject.forEach { (key, value) -> put(key, value) }
                put("hidden", override?.get("hidden") ?: JsonPrimitive(false))
                override?.get("position")?.takeUnless { it is JsonNull }?.let { put("position", it) }
            }
        }.sortedBy { it["position"]?.jsonPrimitive?.int }
        settingsBody = buildJsonObject { put("items", JsonArray(rows)) }.toString()
    }

    private fun scenario(block: suspend TestScope.(SectionPageEditor) -> Unit) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val client = HttpClient(MockEngine(MockEngineConfig().apply {
            this.dispatcher = dispatcher
            addHandler { request ->
                val path = request.url.encodedPath
                if (path.startsWith("/api/v2/profile/sections") && !path.endsWith("/flags")) requests += request.url
                when {
                    path.startsWith("/api/v2/library/") -> {
                        val id = path.substringAfter("/library/").substringBefore('/')
                        respond("""{"sections":[{"id":"recent","section_type":"recently_added","title":"Library $id","items":[]}]}""",
                            HttpStatusCode.OK, json)
                    }
                    request.method == HttpMethod.Put -> {
                        puts += Json.parseToJsonElement((request.body as TextContent).text)
                        settingsAfterPut?.let { settingsBody = it }
                        putGate?.await()
                        val status = putStatuses.removeFirstOrNull() ?: putStatus
                        if (status == HttpStatusCode.NoContent) storeWrite(puts.last().jsonObject)
                        respond("", status)
                    }
                    request.url.encodedPath.endsWith("/flags") -> respond(flags, HttpStatusCode.OK, json)
                    request.url.encodedPath.endsWith("/settings") -> {
                        settingsReads++
                        val status = settingsStatuses.removeFirstOrNull() ?: settingsStatus
                        if (status == HttpStatusCode.OK) respond(settingsBody, status, json)
                        else respond("", status)
                    }
                    else -> respond(overrides, overrideStatuses.removeFirstOrNull() ?: HttpStatusCode.OK, json)
                }
            }
        }))
        try {
            sections = SectionRepository(SectionApi(client,
                sectionItems = LibrarySectionItemsV2Api(client, tokens, ApiV2Gate.Unrestricted)))
            repository = ProfileHomeLayoutRepository(
                ProfileSectionsV2Api(client, tokens, ApiV2Gate.Unrestricted),
                changes,
                newId = { "new-continue" },
                legacy = storeOnDevice,
                sections = sections,
            )
            val vm = HomeSectionsEditorViewModel(repository, homeCache = org.siloserver.silo.repository.port.NoOpHomeCachePort)
            pages = vm.pages(owner.profileId, owner.identityGeneration)
            store.put("editor", vm)
            val home = pages.page(null)
            home.load()
            block(home)
        } finally {
            store.clear(); client.close(); Dispatchers.resetMain()
        }
    }

    @Test
    fun switchingPagesKeepsTheSaveAndPreviewsOnTheirOwnLibrary() = scenario { home ->
        runCurrent()
        requests.clear()
        legacy = LegacyHomeLayout(hiddenSectionIds = setOf("recent"))
        flags = """{"scoped_override_replace":true}"""
        val movies = pages.page(7).also { it.loadIfNeeded() }
        runCurrent()
        assertNotNull(legacy)
        assertNull(movies.state.value.separateNextUp)
        assertEquals("Library 7", movies.state.value.previews["recent"]?.title)
        putGate = CompletableDeferred()
        movies.setHidden("recent", true)
        runCurrent()
        assertEquals(listOf("recent"), puts.single().jsonObject.getValue("listed_ids").jsonArray.map { it.jsonPrimitive.content })
        assertEquals(4, requests.size) // initial rows, preflight rows, overrides, replacement
        assertTrue(requests.all { it.parameters["scope"] == "library" && it.parameters["library_id"] == "7" })

        val series = pages.page(8).also { it.loadIfNeeded() }
        runCurrent()
        assertEquals("Library 8", series.state.value.previews["recent"]?.title)
        assertFalse(series.state.value.rows.first().hidden)
        assertTrue(pages.page(7).state.value.rows.first().hidden)
        assertFalse(home.state.value.rows.first().hidden)
        val done = async { pages.finish() }
        runCurrent()
        assertFalse(done.isCompleted)
        putGate!!.complete(Unit)
        runCurrent()
        assertNull(done.await())
        assertEquals(mapOf(7 to 1L), sections.libraryLayoutRevisions.value)
        assertEquals(0L, changes.revision.value)
    }

    @Test
    fun aLibraryConflictReadsBackThatPageAndBlocksDoneEvenFromHome() = scenario {
        runCurrent()
        val home = pages.page(null).also { it.loadIfNeeded() }
        runCurrent()
        requests.clear()
        val library = pages.page(7).also { it.loadIfNeeded() }
        runCurrent()
        settingsBody = """{"items":[{"id":"replacement","position":0}]}"""
        library.move("continue", -1)
        runCurrent()
        assertTrue(puts.isEmpty())
        assertTrue(requests.all { it.parameters["scope"] == "library" && it.parameters["library_id"] == "7" })
        assertEquals("replacement", library.state.value.rows.single().id)
        assertEquals("recent", home.state.value.rows.first().id)
        assertSame(library, pages.finish())
        library.dismissSaveError()
        assertNull(pages.finish())
        assertEquals(mapOf(7 to 1L), sections.libraryLayoutRevisions.value)
        assertEquals(0L, changes.revision.value)
    }

    @Test
    fun anOldDialogCannotWriteOrLoadAnotherPageUnderANewLogin() = scenario {
        val library = pages.page(7).also { it.loadIfNeeded() }
        runCurrent()
        owner = owner.copy(identityGeneration = owner.identityGeneration + 1)
        requests.clear()
        library.setHidden("recent", true)
        val other = pages.page(8).also { it.loadIfNeeded() }
        runCurrent()
        assertTrue(requests.isEmpty())
        assertTrue(puts.isEmpty())
        assertNotNull(library.state.value.saveError)
        assertNotNull(other.state.value.loadError)
        assertTrue(other.state.value.rows.isEmpty())
    }

    @Test
    fun upgradeKeepsServerOverridesAndDoesNotResurrectLocalChoicesAfterAReset() {
        legacy = LegacyHomeLayout(hiddenSectionIds = setOf("recent"))
        scenario { vm ->
            runCurrent()
            assertFalse(vm.state.value.rows.first().hidden)
            assertNull(legacy)
            overrides = """{"items":[]}"""
            vm.load()
            runCurrent()
            assertTrue(puts.isEmpty())
        }
    }

    @Test
    fun failedImportCanRetryAndOnlyWritesRealRows() {
        flags = """{"scoped_override_replace":true}"""
        overrides = """{"items":[]}"""
        legacy = LegacyHomeLayout(listOf("continue", "system-next-up", "recent"), setOf("recent", "missing"))
        overrideStatuses.add(HttpStatusCode.ServiceUnavailable)
        scenario { vm ->
            runCurrent()
            assertNotNull(legacy)
            assertTrue(puts.isEmpty())
            vm.load()
            runCurrent()
            assertNull(legacy)
            assertEquals(listOf("continue", "recent"), vm.state.value.rows.map { it.id })
            assertTrue(vm.state.value.rows.last().hidden)
            assertEquals(setOf("continue", "recent"), puts.single().jsonObject.getValue("listed_ids")
                .jsonArray.map { it.jsonPrimitive.content }.toSet())
        }
    }

    @Test
    fun aMoveSkipsReadingRowsWithoutMovingThemOnOtherDevices() {
        settingsBody = """{"items":[
            {"id":"recent","position":0},{"id":"books","position":1},{"id":"continue","position":2}
        ]}"""
        scenario {
            runCurrent()
            val tv = HomeSectionsEditorViewModel(repository) { { row -> row.id != "books" } }
                .also { store.put("tv", it) }.pages(owner.profileId, owner.identityGeneration).page(null)
            tv.load()
            runCurrent()
            tv.move("continue", -1)
            runCurrent()
            assertEquals(listOf("continue", "books", "recent"), tv.state.value.rows.map { it.id })
            assertEquals(setOf("books"), tv.state.value.excludedIds)
            assertNull(tv.state.value.saveError)
        }
    }

    @Test
    fun movingARowSavesTheWholeLayoutToTheProfileAndRefreshesHome() = scenario { vm ->
        runCurrent()
        assertEquals(listOf("recent", "continue"), vm.state.value.rows.map { it.id })
        assertFalse(vm.state.value.isLoading)

        vm.move("continue", -1)
        assertEquals(listOf("continue", "recent"), vm.state.value.rows.map { it.id })
        runCurrent()

        assertEquals(
            Json.parseToJsonElement(
                """{"overrides":[
                {"id":"ov-gone","section_id":"gone","hidden":false,"removed":true,"section_type":"","title":"","is_user_added":false,"user_section_type":"","user_title":""},
                {"id":"new-continue","section_id":"continue","position":0,"hidden":false,"removed":false,"section_type":"","title":"","is_user_added":false,"user_section_type":"","user_title":""},
                {"id":"ov-recent","section_id":"recent","position":1,"hidden":false,"removed":false,"section_type":"","title":"New this week","is_user_added":false,"user_section_type":"","user_title":""}
                ]}""",
            ),
            puts.single(),
        )
        assertEquals(1L, changes.revision.value)
        assertNull(vm.state.value.saveError)
    }

    @Test
    fun scopedSaveLeavesUnlistedOverridesWithTheServer() {
        flags = """{"scoped_override_replace":true}"""
        scenario { vm ->
            runCurrent()
            vm.setHidden("recent", true)
            runCurrent()

            val sent = puts.single().jsonObject
            assertEquals(setOf("recent"), sent.getValue("listed_ids").jsonArray.map { it.jsonPrimitive.content }.toSet())
            val only = sent.getValue("overrides").jsonArray.single().jsonObject
            assertEquals(JsonPrimitive("ov-recent"), only["id"])
            assertEquals(JsonPrimitive(true), only["hidden"])
        }
    }

    @Test
    fun staleVisibilityEditPreservesNewerOrderAndOtherRowsOnScopedServer() = staleVisibilityEdit(true)

    @Test
    fun staleVisibilityEditPreservesNewerOrderAndOtherRowsOnLegacyServer() = staleVisibilityEdit(false)

    private fun staleVisibilityEdit(scoped: Boolean) {
        if (scoped) flags = """{"scoped_override_replace":true}"""
        scenario { first ->
            val second = HomeSectionsEditorViewModel(repository).also { store.put("second", it) }.pages(owner.profileId, owner.identityGeneration).page(null)
            second.load()
            runCurrent()
            assertEquals(first.state.value.rows, second.state.value.rows)

            first.move("continue", -1)
            first.setHidden("continue", true)
            runCurrent()
            assertEquals(2, puts.size)
            assertEquals("continue", first.state.value.rows.first().id)
            assertTrue(first.state.value.rows.first().hidden)
            // Web also renames the row and changes its item limit.
            overrides = overrides.replace(""""title":"New this week"""", """"title":"Renamed","item_limit":14""")
            second.setHidden("recent", true)
            runCurrent()

            val sent = puts.last().jsonObject
            val rows = sent.getValue("overrides").jsonArray.map { it.jsonObject }
                .associateBy { it.getValue("section_id").jsonPrimitive.content }
            val recent = rows.getValue("recent")
            assertEquals(JsonPrimitive(1), recent["position"], "a hide must not undo the first editor's move")
            assertEquals(JsonPrimitive(true), recent["hidden"])
            assertEquals(JsonPrimitive("Renamed"), recent["title"])
            assertEquals(JsonPrimitive(14), recent["item_limit"])
            if (scoped) {
                assertEquals(listOf("recent"), sent.getValue("listed_ids").jsonArray.map { it.jsonPrimitive.content })
                assertEquals(setOf("recent"), rows.keys)
            } else {
                assertNull(sent["listed_ids"])
                assertEquals(JsonPrimitive(true), rows.getValue("continue")["hidden"])
                assertEquals(JsonPrimitive(0), rows.getValue("continue")["position"])
                assertEquals(JsonPrimitive(true), rows.getValue("gone")["removed"])
            }
            assertEquals(listOf("continue", "recent"), second.state.value.rows.map { it.id })
            assertTrue(second.state.value.rows.all { it.hidden })
        }
    }

    @Test
    fun hidingACustomRowUsesTheServersOrderForTiedPositions() = scenario { vm ->
        val a = """{"id":"a","is_custom":true,"position":8}"""
        val b = """{"id":"b","is_custom":true,"position":8}"""
        settingsBody = """{"items":[$a,$b]}"""
        overrides = """{"items":[{"id":"a","position":8},{"id":"b","position":8}]}"""
        flags = """{"scoped_override_replace":true}"""
        runCurrent()
        // The server appends the replaced override after the untouched one.
        settingsAfterPut = """{"items":[$b,$a]}"""
        vm.setHidden("a", true)
        runCurrent()

        assertEquals(listOf("b", "a"), vm.state.value.rows.map { it.id })
        assertTrue(vm.state.value.rows.last().hidden)
        assertEquals(JsonArray(listOf(JsonPrimitive("a"))), puts.single().jsonObject["listed_ids"])
    }

    @Test
    fun staleDragCannotUndoAnOrderReceivedDuringTheGesture() = scenario { vm ->
        runCurrent()
        val start = vm.state.value.rows.map { it.id }
        settingsBody = """{"items":[{"id":"continue","position":0},{"id":"recent","position":1}]}"""
        vm.setHidden("recent", true)
        runCurrent()
        assertEquals(start.reversed(), vm.state.value.rows.map { it.id })
        vm.setOrder(start, start)
        runCurrent()
        assertEquals(1, puts.size)
        assertEquals(start.reversed(), vm.state.value.rows.map { it.id })
    }

    @Test
    fun dragCannotRepositionARowAddedDuringTheGesture() = scenario { vm ->
        runCurrent()
        val start = vm.state.value.rows.map { it.id }
        settingsBody = """{"items":[{"id":"new"},{"id":"recent","position":1},{"id":"continue","position":2}]}"""
        vm.setHidden("recent", true)
        runCurrent()
        vm.setOrder(start, start.reversed())
        runCurrent()
        assertEquals(1, puts.size)
        assertEquals(listOf("new", "recent", "continue"), vm.state.value.rows.map { it.id })
        assertNotNull(vm.state.value.saveError)
    }

    @Test
    fun staleReorderPreservesNewerVisibilityAndCustomMetadata() = scenario { vm ->
        runCurrent()
        settingsBody = """{"items":[{"id":"recent","hidden":true},{"id":"continue"}]}"""
        overrides = """{"items":[
            {"id":"ov-recent","section_id":"recent","hidden":true,"title":"New"},
            {"id":"extra","is_user_added":true,"user_config":{"limit":7}}
        ]}"""
        vm.setOrder(listOf("recent", "continue"), listOf("continue", "recent"))
        runCurrent()
        val rows = puts.single().jsonObject.getValue("overrides").jsonArray.map { it.jsonObject }
        val recent = rows.single { it["id"] == JsonPrimitive("ov-recent") }
        assertEquals(JsonPrimitive(true), recent["hidden"])
        assertEquals(JsonPrimitive(1), recent["position"])
        assertEquals(JsonPrimitive("New"), recent["title"])
        assertEquals(JsonPrimitive(7), rows.first()["user_config"]?.jsonObject?.get("limit"))
    }

    @Test
    fun queuedHideCarriesAnUnsentMoveAfterSettingsError() = queuedHideAfterReadError(settingsStatuses)

    @Test
    fun queuedHideCarriesAnUnsentMoveAfterOverridesError() = queuedHideAfterReadError(overrideStatuses)

    private fun queuedHideAfterReadError(statuses: ArrayDeque<HttpStatusCode>) = scenario { vm ->
        runCurrent()
        statuses += HttpStatusCode.InternalServerError
        vm.move("continue", -1)
        vm.setHidden("recent", true)
        runCurrent()

        val rows = puts.single().jsonObject.getValue("overrides").jsonArray.map { it.jsonObject }
        val recent = rows.single { it["section_id"] == JsonPrimitive("recent") }
        assertEquals(JsonPrimitive(1), recent["position"], "the first edit never reached PUT")
        assertEquals(JsonPrimitive(true), recent["hidden"])
        assertNull(vm.state.value.saveError)
    }

    @Test
    fun queuedHideDoesNotReplayAMoveAfter500EvenWhenReadbackMatchesTheBaseline() = scenario { vm ->
        runCurrent()
        putStatuses += HttpStatusCode.InternalServerError
        vm.move("continue", -1)
        vm.setHidden("recent", true)
        runCurrent()

        assertEquals(2, puts.size)
        val last = puts.last().jsonObject.getValue("overrides").jsonArray.map { it.jsonObject }
        assertTrue(last.none { "position" in it }, "a 500 does not prove the move was refused")
        assertTrue(vm.state.value.rows.first { it.id == "recent" }.hidden)
        assertNotNull(vm.state.value.saveError)
    }

    @Test
    fun queuedHideDoesNotReplayAnUncertainMoveWhenReadbackFails() = scenario { vm ->
        runCurrent()
        putStatuses += HttpStatusCode.GatewayTimeout
        settingsStatuses += HttpStatusCode.OK // preflight
        settingsStatuses += HttpStatusCode.ServiceUnavailable // readback
        vm.move("continue", -1)
        vm.setHidden("recent", true)
        runCurrent()
        assertEquals(2, puts.size)
        val last = puts.last().jsonObject.getValue("overrides").jsonArray.map { it.jsonObject }
        assertNotNull(vm.state.value.saveError, "the queued hide must not mask the lost move")
        assertTrue(last.none { "position" in it })
        assertEquals(JsonPrimitive(true), last.single { it["section_id"] == JsonPrimitive("recent") }["hidden"])
    }

    @Test
    fun queuedHideCannotResubmitAMoveRejectedAfterAnotherRowAppeared() = scenario { vm ->
        runCurrent()
        settingsBody = """{"items":[{"id":"recent"},{"id":"new","position":8},{"id":"continue","position":10}]}"""
        vm.setHidden("recent", true)
        vm.move("continue", -1)
        vm.setHidden("continue", true)
        runCurrent()
        assertEquals(2, puts.size)
        val last = puts.last().jsonObject.getValue("overrides").jsonArray.map { it.jsonObject }
        assertTrue(last.none { "position" in it })
        assertEquals(listOf("recent", "new", "continue"), vm.state.value.rows.map { it.id })
        assertTrue(vm.state.value.rows.filterNot { it.id == "new" }.all { it.hidden })
        assertNotNull(vm.state.value.saveError)
    }

    @Test
    fun changedMembershipRefusesTheMoveAndRefreshesTheEditor() = scenario { vm ->
        runCurrent()
        settingsBody = """{"items":[{"id":"recent"},{"id":"new","position":8},{"id":"continue","position":10}]}"""
        vm.move("continue", -1)
        runCurrent()
        assertTrue(puts.isEmpty())
        assertNotNull(vm.state.value.saveError)
        assertEquals(listOf("recent", "new", "continue"), vm.state.value.rows.map { it.id })
    }

    @Test
    fun conflictingPositionsBetweenReadsDoNotProduceAWrite() = scenario { vm ->
        runCurrent()
        overrides = """{"items":[{"id":"ov-recent","section_id":"recent","position":1}]}"""
        vm.setHidden("recent", true)
        runCurrent()
        assertTrue(puts.isEmpty())
        assertNotNull(vm.state.value.saveError)
    }

    @Test
    fun hidingARowSavesItHidden() = scenario { vm ->
        runCurrent()
        vm.setHidden("recent", true)
        runCurrent()

        val rows = puts.single().jsonObject.getValue("overrides").jsonArray.map { it.jsonObject }
        val recent = rows.single { it["section_id"]?.jsonPrimitive?.content == "recent" }
        assertEquals(JsonPrimitive(true), recent["hidden"])
        assertTrue(vm.state.value.rows.single { it.id == "recent" }.hidden)
    }

    @Test
    fun offlineEditDoesNotWriteAndTheNextEditUsesTheRecoveredLayout() = scenario { vm ->
        runCurrent()
        settingsStatus = HttpStatusCode.ServiceUnavailable
        vm.setHidden("recent", true)
        runCurrent()
        assertTrue(puts.isEmpty())
        assertNotNull(vm.state.value.saveError)
        assertFalse(vm.state.value.rows.first().hidden)

        settingsStatus = HttpStatusCode.OK
        settingsBody = """{"items":[{"id":"continue"},{"id":"recent","position":1,"hidden":true}]}"""
        overrides = """{"items":[{"id":"ov-recent","section_id":"recent","position":1,"hidden":true}]}"""
        vm.setHidden("continue", true)
        runCurrent()
        assertEquals(1, puts.size)
        assertTrue(vm.state.value.rows.all { it.hidden })
        assertNull(vm.state.value.saveError)
    }

    @Test
    fun aFailedSaveRestoresThePreviousOrderAndSaysSo() = scenario { vm ->
        runCurrent()
        putStatus = HttpStatusCode.InternalServerError

        vm.move("continue", -1)
        runCurrent()

        assertEquals(listOf("recent", "continue"), vm.state.value.rows.map { it.id })
        assertNotNull(vm.state.value.saveError)
        assertEquals(0L, changes.revision.value)
    }

    // The PUT is not retried, so an error can arrive after the server stored
    // the change. The editor shows what the server has, not the old rows.
    @Test
    fun aSaveTheServerStoredDespiteAnErrorReplyKeepsTheNewRows() = scenario { vm ->
        runCurrent()
        putStatus = HttpStatusCode.GatewayTimeout
        settingsAfterPut = """{"items":[
            {"id":"continue","section_type":"continue_watching","title":"Continue Watching","default_title":"Continue Watching","hidden":false,"is_custom":false,"position":0},
            {"id":"recent","section_type":"recently_added","title":"New this week","default_title":"Recently Added","hidden":false,"is_custom":false,"position":1}
        ]}"""

        vm.move("continue", -1)
        runCurrent()

        assertEquals(listOf("continue", "recent"), vm.state.value.rows.map { it.id })
        assertNull(vm.state.value.saveError)
        assertEquals(1L, changes.revision.value, "Home re-reads the layout that landed")
    }

    @Test
    fun aSecondFailedSaveRestoresTheLastSavedLayoutNotTheFirstUnsavedChange() = scenario { vm ->
        runCurrent()
        putStatus = HttpStatusCode.InternalServerError

        vm.move("continue", -1)
        vm.setHidden("recent", true)
        runCurrent()

        assertEquals(listOf("recent", "continue"), vm.state.value.rows.map { it.id })
        assertFalse(vm.state.value.rows.single { it.id == "recent" }.hidden)
        assertNotNull(vm.state.value.saveError)
    }

    @Test
    fun aFailedSaveKeepsALaterEditThatReturnsToTheSameRows() = scenario { vm ->
        runCurrent()
        // An explicit refusal is safe to carry into the queued correction.
        putStatuses += HttpStatusCode.UnprocessableEntity

        vm.move("continue", -1)
        vm.setHidden("recent", true)
        vm.setHidden("recent", false)
        runCurrent()

        assertEquals(3, puts.size)
        assertEquals(listOf("continue", "recent"), vm.state.value.rows.map { it.id })
        assertNull(vm.state.value.saveError, "a later save stored the change the failed one carried")
    }

    @Test
    fun aReloadDropsTheErrorOfASaveThatFailedBeforeIt() = scenario { vm ->
        runCurrent()
        putStatus = HttpStatusCode.InternalServerError
        putGate = CompletableDeferred()

        vm.move("continue", -1)
        runCurrent()
        vm.load()
        putGate!!.complete(Unit)
        runCurrent()

        assertEquals(listOf("recent", "continue"), vm.state.value.rows.map { it.id })
        assertNull(vm.state.value.saveError)
    }

    // Leaving Settings clears the editor while its save runs. The save still
    // lands, and an editor opened next reads the layout only after it.
    @Test
    fun anEditorOpenedAfterTheLastOneClosedWaitsForItsPendingSave() = scenario { first ->
        runCurrent()
        putGate = CompletableDeferred()

        first.move("continue", -1)
        runCurrent()
        val readsBeforeReopen = settingsReads
        store.clear()
        val secondStore = ViewModelStore()
        try {
            val second = HomeSectionsEditorViewModel(repository).also { secondStore.put("editor", it) }.pages(owner.profileId, owner.identityGeneration).page(null)
            second.load()
            runCurrent()
            assertEquals(readsBeforeReopen, settingsReads, "the layout was read while the save was still running")

            putGate!!.complete(Unit)
            runCurrent()
            assertEquals(1L, changes.revision.value, "the closed editor's save finished")
            assertEquals(readsBeforeReopen + 1, settingsReads)
            assertFalse(second.state.value.isLoading)
        } finally {
            secondStore.clear()
        }
    }

    @Test
    fun aFailedReloadShowsTheErrorInsteadOfTheOldRowsAndCannotSave() = scenario { vm ->
        runCurrent()
        settingsStatus = HttpStatusCode.InternalServerError

        vm.load()
        runCurrent()

        assertTrue(vm.state.value.rows.isEmpty())
        assertNotNull(vm.state.value.loadError)
        vm.setHidden("recent", true)
        runCurrent()
        assertTrue(puts.isEmpty())
    }

    @Test
    fun nextUpRewatchIsHiddenBelowManifestRevision39AndNeverQueriesTheKey() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val effectiveKeyQueries = mutableListOf<List<String>>()
        val client = HttpClient(MockEngine(MockEngineConfig().apply {
            this.dispatcher = dispatcher
            addHandler { request ->
                val path = request.url.encodedPath
                when {
                    path == "/api/v2/settings/contract/capabilities" ->
                        respond("""{"manifest_revision":38,"contract_etag":"e38"}""", HttpStatusCode.OK, json)
                    path == "/api/v2/settings/values/effective" -> {
                        val keys = request.url.parameters.getAll("keys").orEmpty()
                        effectiveKeyQueries += keys
                        assertFalse(SettingKeys.UI_NEXT_UP_REWATCH in keys)
                        respond(
                            """{"revision":1,"items":[{"key":"ui.next_up_mode","value":"combined","source":"default","constrained":false}]}""",
                            HttpStatusCode.OK,
                            json,
                        )
                    }
                    path.endsWith("/flags") -> respond(flags, HttpStatusCode.OK, json)
                    path.endsWith("/settings") -> respond(settingsBody, HttpStatusCode.OK, json)
                    else -> respond(overrides, HttpStatusCode.OK, json)
                }
            }
        }))
        try {
            val settingsRepo = SettingsRepository(SettingsApi(SettingsV2Api(client, tokens, ApiV2Gate.Unrestricted)))
            val repo = ProfileHomeLayoutRepository(ProfileSectionsV2Api(client, tokens, ApiV2Gate.Unrestricted), changes)
            val vm = HomeSectionsEditorViewModel(repo, settings = settingsRepo).also { store.put("rev38", it) }
            val home = vm.pages(owner.profileId, owner.identityGeneration).page(null)
            home.load()
            runCurrent()

            assertEquals(false, home.state.value.separateNextUp)
            assertNull(home.state.value.nextUpRewatch)
            assertEquals(listOf(listOf(SettingKeys.UI_NEXT_UP_MODE)), effectiveKeyQueries)
        } finally {
            store.clear(); client.close(); Dispatchers.resetMain()
        }
    }

    @Test
    fun nextUpRewatchLoadsTogglesOptimisticallyRefreshesHomeAndDetailAndRollsBackOnError() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        var serverRewatch = false
        var failNextPut = false
        var putGateLocal: CompletableDeferred<Unit>? = null
        val detailInvalidations = mutableListOf<AuthScopeSnapshot>()
        val writtenScopes = mutableListOf<String?>()
        val client = HttpClient(MockEngine(MockEngineConfig().apply {
            this.dispatcher = dispatcher
            addHandler { request ->
                val path = request.url.encodedPath
                when {
                    path == "/api/v2/settings/contract/capabilities" ->
                        respond("""{"manifest_revision":39,"contract_etag":"e39"}""", HttpStatusCode.OK, json)
                    path == "/api/v2/settings/values/effective" -> {
                        val keys = request.url.parameters.getAll("keys").orEmpty()
                        val items = buildList {
                            if (SettingKeys.UI_NEXT_UP_MODE in keys) {
                                add("""{"key":"ui.next_up_mode","value":"combined","source":"default","constrained":false}""")
                            }
                            if (SettingKeys.UI_NEXT_UP_REWATCH in keys) {
                                add("""{"key":"ui.next_up_rewatch","value":$serverRewatch,"source":"profile","constrained":false}""")
                            }
                        }
                        respond("""{"revision":2,"items":[${items.joinToString(",")}]}""", HttpStatusCode.OK, json)
                    }
                    path == "/api/v2/settings/values/${SettingKeys.UI_NEXT_UP_REWATCH}" && request.method == HttpMethod.Put -> {
                        writtenScopes += request.url.parameters["scope"]
                        val value = Json.parseToJsonElement((request.body as TextContent).text)
                            .jsonObject.getValue("value").jsonPrimitive.boolean
                        putGateLocal?.await()
                        if (failNextPut) {
                            respond("""{"title":"error","status":500,"detail":"boom"}""", HttpStatusCode.InternalServerError, json)
                        } else {
                            serverRewatch = value
                            respond(
                                """{"key":"ui.next_up_rewatch","scope":"profile","profile_id":"${owner.profileId}","value":$value,"revision":3}""",
                                HttpStatusCode.OK,
                                json,
                            )
                        }
                    }
                    path.endsWith("/flags") -> respond(flags, HttpStatusCode.OK, json)
                    path.endsWith("/settings") -> respond(settingsBody, HttpStatusCode.OK, json)
                    else -> respond(overrides, HttpStatusCode.OK, json)
                }
            }
        })) { install(ContentNegotiation) { json(SiloJson) } }
        try {
            val settingsRepo = SettingsRepository(SettingsApi(SettingsV2Api(client, tokens, ApiV2Gate.Unrestricted)))
            val repo = ProfileHomeLayoutRepository(ProfileSectionsV2Api(client, tokens, ApiV2Gate.Unrestricted), changes)
            val vm = HomeSectionsEditorViewModel(
                repository = repo,
                settings = settingsRepo,
                onNextUpRewatchChanged = { detailInvalidations += it },
            ).also { store.put("rev39", it) }
            val editorPages = vm.pages(owner.profileId, owner.identityGeneration)
            val home = editorPages.page(null)
            home.load()
            runCurrent()

            assertEquals(false, home.state.value.nextUpRewatch)

            // Optimistic toggle updates immediately before the PUT completes.
            putGateLocal = CompletableDeferred()
            home.toggleNextUpRewatch()
            assertEquals(true, home.state.value.nextUpRewatch)
            assertEquals(1, home.state.value.pendingSaves)
            runCurrent()
            putGateLocal!!.complete(Unit)
            putGateLocal = null
            runCurrent()

            assertEquals(true, home.state.value.nextUpRewatch)
            assertEquals(0, home.state.value.pendingSaves)
            assertNull(home.state.value.saveError)
            assertEquals(listOf<String?>("profile"), writtenScopes)
            assertEquals(1L, changes.revision.value)
            assertEquals(listOf(owner), detailInvalidations)

            // Failed toggle rolls back to server value without bumping Home/detail caches.
            failNextPut = true
            home.toggleNextUpRewatch()
            assertEquals(false, home.state.value.nextUpRewatch)
            runCurrent()

            assertEquals(true, home.state.value.nextUpRewatch)
            assertNotNull(home.state.value.saveError)
            assertEquals(1L, changes.revision.value)
            assertEquals(1, detailInvalidations.size)

            // Library pages never expose Home's Next Up rewatch toggle.
            val library = editorPages.page(7)
            library.load()
            runCurrent()
            assertNull(library.state.value.nextUpRewatch)
        } finally {
            store.clear(); client.close(); Dispatchers.resetMain()
        }
    }

    @Test
    fun nextUpRewatchIsHiddenWhenConstrainedByPolicy() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val client = HttpClient(MockEngine(MockEngineConfig().apply {
            this.dispatcher = dispatcher
            addHandler { request ->
                val path = request.url.encodedPath
                when {
                    path == "/api/v2/settings/contract/capabilities" ->
                        respond("""{"manifest_revision":39,"contract_etag":"e39"}""", HttpStatusCode.OK, json)
                    path == "/api/v2/settings/values/effective" -> {
                        val keys = request.url.parameters.getAll("keys").orEmpty()
                        val item = if (SettingKeys.UI_NEXT_UP_REWATCH in keys) {
                            """{"key":"ui.next_up_rewatch","value":false,"source":"default","constrained":true,"stored_value":true,"constraint_kind":"locked"}"""
                        } else {
                            """{"key":"ui.next_up_mode","value":"combined","source":"default","constrained":false}"""
                        }
                        respond("""{"revision":2,"items":[$item]}""", HttpStatusCode.OK, json)
                    }
                    path.endsWith("/flags") -> respond(flags, HttpStatusCode.OK, json)
                    path.endsWith("/settings") -> respond(settingsBody, HttpStatusCode.OK, json)
                    else -> respond(overrides, HttpStatusCode.OK, json)
                }
            }
        }))
        try {
            val settingsRepo = SettingsRepository(SettingsApi(SettingsV2Api(client, tokens, ApiV2Gate.Unrestricted)))
            val repo = ProfileHomeLayoutRepository(ProfileSectionsV2Api(client, tokens, ApiV2Gate.Unrestricted), changes)
            val vm = HomeSectionsEditorViewModel(repo, settings = settingsRepo).also { store.put("locked", it) }
            val home = vm.pages(owner.profileId, owner.identityGeneration).page(null)
            home.load()
            runCurrent()

            assertEquals(false, home.state.value.separateNextUp)
            assertNull(home.state.value.nextUpRewatch)
        } finally {
            store.clear(); client.close(); Dispatchers.resetMain()
        }
    }
}
