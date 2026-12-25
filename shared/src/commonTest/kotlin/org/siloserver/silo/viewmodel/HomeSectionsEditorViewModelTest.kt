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
import org.siloserver.silo.model.section.NewRow
import org.siloserver.silo.network.*
import org.siloserver.silo.network.api.SectionApi
import org.siloserver.silo.network.api.SettingsApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.network.apiv2.LibrarySectionItemsV2Api
import org.siloserver.silo.repository.SectionRepository
import org.siloserver.silo.network.apiv2.ProfileSectionsV2Api
import org.siloserver.silo.network.apiv2.SettingsV2Api
import org.siloserver.silo.repository.HomeLayoutChanges
import org.siloserver.silo.repository.LegacyHomeLayout
import org.siloserver.silo.repository.LegacyHomeLayoutStore
import org.siloserver.silo.repository.ProfileHomeLayoutRepository
import org.siloserver.silo.repository.SettingsRepository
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
    /** Statuses for the next PUTs in turn; 204 once they run out. */
    private val putStatuses = ArrayDeque<HttpStatusCode>()
    private var putGate: CompletableDeferred<Unit>? = null
    private val overrideStatuses = ArrayDeque<HttpStatusCode>()
    private val settingsStatuses = ArrayDeque<HttpStatusCode>()
    private val puts = mutableListOf<JsonElement>()
    private val changes = HomeLayoutChanges()
    /** Owns the editor [scenario] opens, as the Interface settings entry does on phone. */
    private val store = ViewModelStore()
    private lateinit var repository: ProfileHomeLayoutRepository
    private lateinit var sections: SectionRepository
    private lateinit var pages: SectionEditorPages
    private val requests = mutableListOf<Url>()
    private var manifestRevision = 0
    /** The two Home switches as the server holds them; a read naming any other setting is refused. */
    private val stored = mutableMapOf("home.hide_watched_items" to true, "ui.next_up_new_releases_first" to false)
    private val settingWrites = mutableListOf<Pair<String, String>>()
    /** Statuses for the next setting writes in turn, whether the server stored the value or not. */
    private val settingStatuses = ArrayDeque<Pair<HttpStatusCode, Boolean>>()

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
                    path.endsWith("/settings/contract/capabilities") ->
                        respond("""{"api_version":1,"manifest_revision":$manifestRevision}""", HttpStatusCode.OK, json)
                    path.endsWith("/settings/values/effective") -> {
                        val keys = request.url.parameters.getAll("keys").orEmpty()
                        val known = keys.filter { it in stored }
                        respond("""{"revision":1,"items":[${known.joinToString { """{"key":"$it","value":${stored[it]},"source":"profile"}""" }}]}""",
                            if (known == keys) HttpStatusCode.OK else HttpStatusCode.NotFound, json)
                    }
                    path.startsWith("/api/v2/settings/values/") -> {
                        val key = path.substringAfterLast('/')
                        val value = Json.parseToJsonElement((request.body as TextContent).text).jsonObject.getValue("value").jsonPrimitive
                        settingWrites += key to value.content
                        val (status, stores) = settingStatuses.removeFirstOrNull() ?: (HttpStatusCode.OK to true)
                        if (stores) stored[key] = value.boolean
                        respond("""{"key":"$key","scope":"profile","profile_id":"p","value":$value,"revision":2}""", status, json)
                    }
                    path.startsWith("/api/v2/library/") -> {
                        val id = path.substringAfter("/library/").substringBefore('/')
                        respond("""{"sections":[{"id":"recent","section_type":"recently_added","title":"Library $id","items":[]}]}""",
                            HttpStatusCode.OK, json)
                    }
                    request.method == HttpMethod.Put -> {
                        puts += Json.parseToJsonElement((request.body as TextContent).text)
                        putGate?.await()
                        val status = putStatuses.removeFirstOrNull() ?: HttpStatusCode.NoContent
                        if (status == HttpStatusCode.NoContent) storeWrite(puts.last().jsonObject)
                        respond("", status)
                    }
                    request.method == HttpMethod.Delete -> respond("", HttpStatusCode.NoContent)
                    request.url.encodedPath.endsWith("/flags") -> respond(flags, HttpStatusCode.OK, json)
                    request.url.encodedPath.endsWith("/settings") -> {
                        val status = settingsStatuses.removeFirstOrNull() ?: HttpStatusCode.OK
                        if (status == HttpStatusCode.OK) respond(settingsBody, status, json)
                        else respond("", status)
                    }
                    else -> respond(overrides, overrideStatuses.removeFirstOrNull() ?: HttpStatusCode.OK, json)
                }
            }
        })).config { install(ContentNegotiation) { json(SiloJson) } }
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
            val settings = SettingsRepository(SettingsApi(SettingsV2Api(client, tokens, ApiV2Gate.Unrestricted)))
            val vm = HomeSectionsEditorViewModel(repository, settings, org.siloserver.silo.repository.port.NoOpHomeCachePort)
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
    fun homeOffersOnlyTheSwitchesTheServerHas() {
        for ((revision, offered) in listOf(
            11 to emptyMap(),
            12 to mapOf(HomeSwitch.HideWatchedItems to true),
            18 to mapOf(HomeSwitch.NewReleasesFirst to false, HomeSwitch.HideWatchedItems to true),
        )) {
            manifestRevision = revision
            scenario { home ->
                val library = pages.page(7).also { it.load() }
                runCurrent()
                assertEquals(offered, home.state.value.switches, "revision $revision")
                assertEquals(emptyMap(), library.state.value.switches)
            }
        }
    }

    @Test
    fun aSwitchIsSavedToTheProfileAndRefreshesHome() {
        manifestRevision = 18
        scenario { vm ->
            runCurrent()
            val before = changes.revision.value
            vm.setSwitch(HomeSwitch.NewReleasesFirst, true)
            assertEquals(true, vm.state.value.switches[HomeSwitch.NewReleasesFirst])
            runCurrent()
            assertEquals(listOf("ui.next_up_new_releases_first" to "true"), settingWrites)
            assertEquals(true, vm.state.value.switches[HomeSwitch.NewReleasesFirst])
            assertNull(vm.state.value.saveError)
            assertEquals(before + 1, changes.revision.value)
        }
    }

    @Test
    fun aRefusedSwitchGoesBackAndALostReplyDoesNot() {
        manifestRevision = 18
        scenario { vm ->
            runCurrent()
            settingStatuses.add(HttpStatusCode.InternalServerError to false)
            vm.setSwitch(HomeSwitch.HideWatchedItems, false)
            runCurrent()
            assertEquals(true, vm.state.value.switches[HomeSwitch.HideWatchedItems])
            assertNotNull(vm.state.value.saveError)
            settingStatuses.add(HttpStatusCode.InternalServerError to true)
            vm.setSwitch(HomeSwitch.HideWatchedItems, false)
            runCurrent()
            assertEquals(false, vm.state.value.switches[HomeSwitch.HideWatchedItems])
            assertNull(vm.state.value.saveError)
        }
    }

    @Test
    fun aQuickSecondChangeIsNotUndoneByTheFirstSave() {
        manifestRevision = 18
        scenario { vm ->
            runCurrent()
            settingStatuses.add(HttpStatusCode.InternalServerError to false)
            settingStatuses.add(HttpStatusCode.InternalServerError to false)
            vm.setSwitch(HomeSwitch.HideWatchedItems, false)
            vm.setSwitch(HomeSwitch.HideWatchedItems, true)
            vm.setSwitch(HomeSwitch.HideWatchedItems, false)
            runCurrent()
            assertEquals(listOf("false", "true", "false"), settingWrites.map { it.second })
            assertEquals(false, vm.state.value.switches[HomeSwitch.HideWatchedItems])
            assertEquals(false, stored["home.hide_watched_items"])
            assertNull(vm.state.value.saveError)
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
    fun aResetDeletesOnlyItsOwnPageOfTheSignedInProfile() = scenario {
        val library = pages.page(7).also { it.load() }
        runCurrent()
        requests.clear()
        library.resetToServerDefault()
        runCurrent()
        assertTrue(requests.isNotEmpty())
        assertTrue(requests.all { it.parameters["scope"] == "library" && it.parameters["library_id"] == "7" })
        assertEquals(0L, changes.revision.value)

        owner = owner.copy(identityGeneration = owner.identityGeneration + 1)
        requests.clear()
        library.resetToServerDefault()
        runCurrent()
        assertTrue(requests.isEmpty())
        assertNotNull(library.state.value.saveError)
    }

    @Test
    fun deletingAndAddingARowLeavesTheRestOfThePageAlone() {
        val mine = """{"id":"mine","section_type":"hidden_gems","title":"Mine","is_custom":true,"position":2}"""
        val saved = """{"id":"mine","section_id":"","is_user_added":true,"user_section_type":"hidden_gems","user_title":"Mine","position":2}"""
        for (scoped in listOf(true, false)) {
            flags = """{"scoped_override_replace":$scoped}"""
            settingsBody = settings.replace("]}", ",$mine]}")
            overrides = """{"items":[{"id":"ov-gone","section_id":"gone","removed":true},$saved]}"""
            scenario { vm ->
                runCurrent()
                vm.deleteRow("recent") // a server row
                vm.deleteRow("mine")
                runCurrent()
                val delete = puts.single().jsonObject
                assertEquals(if (scoped) emptyList() else listOf("ov-gone"), delete.ids())
                assertEquals(if (scoped) listOf("mine") else null, delete["listed_ids"]?.jsonArray?.map { it.jsonPrimitive.content })

                settingsBody = settings
                vm.addRow(NewRow("hidden_gems", "Gems", buildJsonObject { put("max_play_count", 2) }))
                runCurrent()
                val add = puts.last().jsonObject
                assertEquals(if (scoped) listOf("new-continue") else listOf("ov-gone", "new-continue"), add.ids())
                val row = add.getValue("overrides").jsonArray.last().jsonObject
                assertEquals(listOf("", "true", "hidden_gems", "Gems"),
                    listOf("section_id", "is_user_added", "user_section_type", "user_title").map { row.getValue(it).jsonPrimitive.content })
                assertEquals(buildJsonObject { put("max_play_count", 2) }, row["user_config"])
            }
            puts.clear()
        }
    }

    @Test
    fun aRowMadeIntoAnotherOneElsewhereIsNotDeleted() {
        fun page(type: String, title: String) = settings.replace("]}",
            """,{"id":"mine","section_type":"$type","title":"$title","is_custom":true,"position":2}]}""")
        settingsBody = page("hidden_gems", "Mine")
        overrides = """{"items":[{"id":"mine","is_user_added":true,"user_section_type":"hidden_gems","user_title":"Mine","position":2}]}"""
        scenario { vm ->
            runCurrent()
            settingsBody = page("collection", "New")
            vm.deleteRow("mine")
            runCurrent()
            assertTrue(puts.isEmpty(), "the viewer never saw this row")
            assertNotNull(vm.state.value.saveError)
            assertEquals("New", vm.state.value.rows.last().title)

            settingsBody = settings // now hidden from the page, but still stored
            vm.deleteRow("mine")
            runCurrent()
            assertTrue(puts.isEmpty())
            assertEquals(listOf("recent", "continue"), vm.state.value.rows.map { it.id })
        }
    }

    private fun JsonObject.ids() = getValue("overrides").jsonArray.map { it.jsonObject.getValue("id").jsonPrimitive.content }
}
