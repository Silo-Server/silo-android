package org.siloserver.silo.common.downloads

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.impl.WorkManagerImpl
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
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.siloserver.silo.common.data.db.SiloDatabase
import org.siloserver.silo.common.settings.PlayerSettingsStore
import org.siloserver.silo.model.download.DownloadQuality
import org.siloserver.silo.model.download.DownloadRecord
import org.siloserver.silo.model.download.DownloadSidecar
import org.siloserver.silo.network.AndroidServerRegistry
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.DefaultIdentityTransitionBarrier
import org.siloserver.silo.network.DeviceMetadataProvider
import org.siloserver.silo.network.DurableLoginAuthority
import org.siloserver.silo.network.DurableLoginAuthorityProvider
import org.siloserver.silo.network.SiloDeviceMetadata
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.api.CatalogApi
import org.siloserver.silo.network.api.DownloadsApi
import org.siloserver.silo.network.api.ProfileApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.network.apiv2.DownloadCreationV2Api
import org.siloserver.silo.network.apiv2.DownloadRegistryV2Api
import org.siloserver.silo.repository.CatalogRepository
import org.siloserver.silo.repository.DownloadsRepository
import org.siloserver.silo.repository.ProfileRepository
import java.io.IOException
import java.lang.reflect.Proxy
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull

/** Which files a season or series download starts, against a server that keeps what it has already registered. */
@RunWith(RobolectricTestRunner::class)
class DownloadEnqueuerBatchTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val db = Room.inMemoryDatabaseBuilder(context, SiloDatabase::class.java).allowMainThreadQueries().build()
    private val metadata = DownloadMetadataStore(db)
    private val storage = DownloadStorage(context.filesDir)
    // No schedulers: work is stored and stays queued, as it does while waiting for Wi-Fi.
    private val workManager = WorkManagerImpl(
        context, Configuration.Builder().build(), schedulersCreator = { _, _, _, _, _, _ -> emptyList() },
    )

    private data class Entry(val id: String, val episode: String, val file: Int, val quality: String, val status: String, val revision: Int)

    /** The files of each episode, first the one the server prefers, one page per episode. */
    private var episodes = linkedMapOf("e1" to listOf(10), "e2" to listOf(20))
    private val entries = linkedMapOf<String, Entry>()
    private var losesAnswerOfPage: Int? = null
    private var posts = 0

    private val client = HttpClient(MockEngine { request ->
        val body = when {
            request.url.encodedPath == "/api/v2/capabilities/downloads" ->
                """{"revision":"1","state":"available","enabled":true,"download_allowed":true,"bulk_quality":true,"batch_version":true}"""
            request.url.encodedPath != "/api/v2/downloads" -> return@MockEngine respond("{}", HttpStatusCode.NotFound)
            request.method == HttpMethod.Get -> """{"items":[${entries.values.joinToString(transform = ::json)}],"page":{"has_more":false}}"""
            else -> {
                posts++
                val page = request.url.parameters["cursor"]?.toInt() ?: 0
                val sent = SiloJson.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                val (episode, files) = episodes.entries.elementAt(page)
                val file = sent["media_file_id"]?.jsonPrimitive?.content?.toInt()?.takeIf { it in files } ?: files.first()
                val quality = sent.getValue("quality").jsonPrimitive.content
                val existing = entries[episode]
                val expected = sent.getValue("expected_entries").jsonObject[episode]?.jsonObject
                // An existing entry stays as it is unless the page names it by ID and revision.
                if (existing == null) {
                    entries[episode] = Entry("entry-$episode", episode, file, quality, "ready", revision = 1)
                } else if (expected != null) {
                    assertEquals(existing.id, expected["id"]?.jsonPrimitive?.content)
                    assertEquals("${existing.revision}", expected["revision"]?.jsonPrimitive?.content)
                    if (existing.file != file || existing.quality != quality || existing.status == "failed") {
                        entries[episode] = existing.copy(file = file, quality = quality, status = "ready", revision = existing.revision + 1)
                    }
                }
                if (page == losesAnswerOfPage) throw IOException("connection lost")
                val next = if (page < episodes.size - 1) """{"has_more":true,"next_cursor":"${page + 1}"}""" else """{"has_more":false}"""
                """{"items":[${json(entries.getValue(episode))}],"skipped":[],"batch_id":${sent["batch_id"]},"page":$next}"""
            }
        }
        val status = if (request.method == HttpMethod.Post) HttpStatusCode.Accepted else HttpStatusCode.OK
        respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))
    }) { install(ContentNegotiation) { json(SiloJson) } }

    private fun json(entry: Entry) = """{"id":"${entry.id}","content_id":"series","episode_id":"${entry.episode}",
        "media_file_id":"${entry.file}","device_id":"device","file_size":100,"bytes_sent":0,"kind":"queued","status":"${entry.status}",
        "quality":"${entry.quality}","effective_quality":"${entry.quality}","delivery_format":"original","target_bitrate_kbps":0,
        "revision":${entry.revision},"created_at":"2026-01-01T00:00:00Z"}"""

    private val scope = AuthScopeSnapshot(
        DownloadEnqueuer.DEFAULT_SERVER_ID, DownloadEnqueuer.DEFAULT_PROFILE_ID, "https://example.invalid", profileToken = null,
    )
    private val tokens = object : TokenManager by TokenManagerImpl() { override suspend fun snapshotCurrentScope() = scope }
    private val devices = object : DeviceMetadataProvider { override suspend fun current() = SiloDeviceMetadata("device", "Phone", "Android") }
    private val authorities = object : DurableLoginAuthorityProvider {
        override suspend fun snapshotDurableLoginAuthority() = DurableLoginAuthority("login", scope)
    }
    private val transitions = DefaultIdentityTransitionBarrier()
    private val registry = DownloadRegistryV2Api(client, tokens, devices, ApiV2Gate.Unrestricted)
    private val repository = DownloadsRepository(
        DownloadsApi(registry, tokens, DownloadCreationV2Api(client, tokens, devices, registry, ApiV2Gate.Unrestricted)),
        authorities = authorities, devices = devices, identityTransitions = transitions,
    )
    private val settings = Proxy.newProxyInstance(
        PlayerSettingsStore::class.java.classLoader, arrayOf(PlayerSettingsStore::class.java),
    ) { _, method, _ ->
        check(method.name == "getDownloadsWifiOnlyFlow") { method.name }
        flowOf(true)
    } as PlayerSettingsStore
    private val enqueuer = DownloadEnqueuer(
        context, repository, AndroidServerRegistry(context.getSharedPreferences("servers", Context.MODE_PRIVATE)),
        ProfileRepository(ProfileApi(client, ApiV2Gate.Unrestricted), tokens), settings, CatalogRepository(CatalogApi(client)),
        storage, metadata, authorities, transitions, devices,
    )

    /** What this device is fetching for [fileId], null when nothing. */
    private suspend fun started(fileId: Int): DownloadRecord? =
        metadata.readSidecar(scope.serverId, "", DownloadEnqueuer.DEFAULT_PROFILE_ID, fileId)?.record?.also {
            assertEquals(1, workManager.getWorkInfosForUniqueWork(DownloadWorker.tagFor(it.id)).get().size)
        }

    @BeforeTest
    fun setUp() = WorkManagerImpl.setDelegate(workManager)

    @AfterTest
    fun tearDown() {
        WorkManagerImpl.setDelegate(null)
        workManager.workDatabase.close()
        db.close()
        client.close()
    }

    @Test
    fun `a page that fails leaves the earlier ones downloading in the quality asked for`() = runTest {
        repository.refreshCapability()
        losesAnswerOfPage = 1
        var accepted = false

        val first = enqueuer.startBatch("series", null, DownloadQuality.Mbps2, null) { accepted = true }

        assertIs<ApiResult.NetworkError>(first)
        assertFalse(accepted)
        assertEquals("2mbps", started(10)?.quality)
        assertNull(started(20))

        losesAnswerOfPage = null
        assertIs<ApiResult.Success<Unit>>(enqueuer.startBatch("series", null, DownloadQuality.Mbps5, null))

        // The one on its way is left alone. The one the server registered without this device knowing follows the new choice.
        assertEquals("2mbps", started(10)?.quality)
        assertEquals("2mbps", entries.getValue("e1").quality)
        assertEquals("5mbps", started(20)?.quality)
    }

    @Test
    fun `an episode that failed in another version starts again in the one chosen`() = runTest {
        repository.refreshCapability()
        episodes = linkedMapOf("e1" to listOf(10, 11))
        entries["e1"] = Entry("entry-e1", "e1", file = 10, quality = "original", status = "failed", revision = 3)
        val profile = DownloadEnqueuer.DEFAULT_PROFILE_ID
        storage.prepareWrite(scope.serverId, "", profile, 10, fileName = "e1.mkv").openOutputStream().use { it.write(ByteArray(100)) }
        val failed = DownloadRecord(id = "entry-e1", contentId = "e1", mediaFileId = 10, kind = "queued", status = "failed", createdAt = "")
        metadata.writeSidecar(scope.serverId, "", profile, DownloadSidecar(record = failed, title = "Series", updatedAtMs = 1))
        assertEquals(100, storage.totalBytesUsed())

        assertIs<ApiResult.Success<Unit>>(enqueuer.startBatch("series", 1, DownloadQuality.Mbps2, templateFileId = 11))

        assertEquals("2mbps", started(11)?.quality)
        assertNull(started(10))
        assertEquals(0, storage.totalBytesUsed(), "the partial of the version it replaces")
        assertEquals(1, posts)
    }
}
