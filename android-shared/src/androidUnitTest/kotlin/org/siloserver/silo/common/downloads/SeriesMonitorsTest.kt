package org.siloserver.silo.common.downloads

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.common.data.db.SiloDatabase
import org.siloserver.silo.common.settings.PlayerSettingsStore
import org.siloserver.silo.model.download.DownloadCapability
import org.siloserver.silo.model.download.DownloadRecord
import org.siloserver.silo.model.download.DownloadSidecar
import org.siloserver.silo.model.download.DownloadsListResponse
import org.siloserver.silo.model.download.SeriesMonitor
import org.siloserver.silo.model.server.ServerEntry
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.DefaultIdentityTransitionBarrier
import org.siloserver.silo.network.DeviceMetadataProvider
import org.siloserver.silo.network.DurableLoginAuthority
import org.siloserver.silo.network.DurableLoginAuthorityProvider
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.network.SiloDeviceMetadata
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.api.CatalogApi
import org.siloserver.silo.network.api.DownloadsApi
import org.siloserver.silo.network.api.ProfileApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.network.apiv2.CatalogV2Api
import org.siloserver.silo.network.apiv2.DownloadCreationV2Api
import org.siloserver.silo.network.apiv2.DownloadMonitorV2Api
import org.siloserver.silo.network.apiv2.DownloadRegistryV2Api
import org.siloserver.silo.repository.CatalogRepository
import org.siloserver.silo.repository.DownloadsRepository
import org.siloserver.silo.repository.ProfileRepository
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SeriesMonitorsTest {
    @Test
    fun `only what a monitor itself registered is downloaded without asking`() {
        val mine = entry("mine", batch = "m1", file = 1)
        val failed = entry("failed", batch = "m1", file = 6, status = "failed")
        val registry = listOf(
            mine,
            entry("another batch", batch = "b", file = 2),
            entry("no batch", batch = null, file = 3),
            entry("refused monitor", batch = "m2", file = 4, series = "restricted"),
            entry("saved", batch = "m1", file = 5),
            entry("other copy of a saved file", batch = "m1", file = 5),
            failed,
        )
        val saved = listOf(DownloadSidecar(record = entry("saved", batch = "m1", file = 5), title = "Series", updatedAtMs = 1))
        val monitor = SeriesMonitor("m1", "series", "future", null, emptyList(), false, 0, "original", true, "v1")

        assertEquals(mapOf(monitor to listOf(mine, failed)), newMonitoredEpisodes(registry, saved, synced = listOf(monitor)))
    }

    @Test
    fun `an episode downloaded by hand while a sync reads its page stays as it is`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val db = Room.inMemoryDatabaseBuilder(context, SiloDatabase::class.java).allowMainThreadQueries().build()
        val rows = DownloadMetadataStore(db)
        val byHand = entry("e1", batch = null, file = 1)
        val server = HttpClient(MockEngine { request ->
            val path = request.url.encodedPath
            if (path.endsWith("/items/e1")) {
                rows.writeSidecar(SCOPE.serverId, "account", "profile", DownloadSidecar(record = byHand, title = "By hand", updatedAtMs = 1))
            }
            val body = when {
                path.endsWith("/subscriptions") -> """{"items":[$MONITOR],"page":{"has_more":false}}"""
                path.endsWith("/sync") -> """{"subscription_id":"m1","registered":2,"page":{"has_more":false}}"""
                else -> """{"content_id":"${path.substringAfterLast('/')}","type":"episode","title":"Series","cast":[],"crew":[],"subtitles":[],"versions":[]}"""
            }
            respond(body, headers = headersOf(HttpHeaders.ContentType, "application/json"))
        }) { install(ContentNegotiation) { json(SiloJson) } }

        monitors(context, db, rows, server, registered = listOf(entry("e1", batch = "m1", file = 1), entry("e2", batch = "m1", file = 2))).sync()

        val saved = rows.listSidecars(SCOPE.serverId, "account", "profile").associate { it.record.id to (it.title to it.record.batchId) }
        assertEquals(mapOf("e1" to ("By hand" to null), "e2" to ("Series" to "m1")), saved)
        db.close()
    }

    private fun monitors(
        context: Application, db: SiloDatabase, rows: DownloadMetadataStore, server: HttpClient, registered: List<DownloadRecord>,
    ): SeriesMonitors {
        val tokens = object : TokenManager by TokenManagerImpl() { override suspend fun snapshotCurrentScope() = SCOPE }
        val login = object : DurableLoginAuthorityProvider, DeviceMetadataProvider {
            override suspend fun snapshotDurableLoginAuthority() = DurableLoginAuthority("login", SCOPE)
            override suspend fun current() = SiloDeviceMetadata("device", "Phone", "android")
        }
        val gate = ApiV2Gate.Unrestricted
        val transitions = DefaultIdentityTransitionBarrier()
        val registryApi = DownloadRegistryV2Api(server, tokens, login, gate)
        val downloads = DownloadsRepository(
            object : DownloadsApi(registryApi, tokens, creation = DownloadCreationV2Api(server, tokens, login, registryApi, gate)) {
                override suspend fun list(scope: AuthScopeSnapshot?) = ApiResult.Success(DownloadsListResponse(registered))
                override suspend fun capability() = ApiResult.Success(DownloadCapability(
                    enabled = true, downloadAllowed = true, seriesMonitoring = true,
                    subscriptionReads = true, subscriptionMutations = true, boundedSubscriptionSync = true,
                ))
            },
            authorities = login, devices = login, identityTransitions = transitions,
        )
        val catalog = CatalogRepository(CatalogApi(server, CatalogV2Api(server, gate, tokens)), identityTransitions = transitions)
        val settings = object : PlayerSettingsStore by notFaked<PlayerSettingsStore>() {
            override val downloadsWifiOnlyFlow = MutableStateFlow(false)
        }
        val servers = object : ServerRegistry by notFaked<ServerRegistry>() {
            override val activeEntry = MutableStateFlow<ServerEntry?>(null)
        }
        val storage = DownloadStorage(context.filesDir)
        return SeriesMonitors(
            api = DownloadMonitorV2Api(server, tokens, login, gate),
            db = db,
            downloads = downloads,
            metadata = rows,
            enqueuer = DownloadEnqueuer(
                context, downloads, servers, ProfileRepository(ProfileApi(server, gate), tokens), settings, catalog,
                storage, rows, authorities = login, transitions = transitions, devices = login,
            ),
            catalog = catalog,
            watched = WatchedEpisodeFiles(db, rows, storage),
            localCopies = RevokedDownloadCleanup(context, storage, rows),
            settings = settings,
            registry = servers,
            authorities = login,
            transitions = transitions,
            isMetered = { false },
            onEpisodesQueued = { _, _ -> },
            requestSync = {},
        )
    }

    private fun entry(id: String, batch: String?, file: Int, series: String = "series", status: String = "ready") = DownloadRecord(
        id = id, contentId = series, episodeId = "e$file", batchId = batch, mediaFileId = file, fileSize = 1, bytesSent = 0,
        kind = "queued", status = status, createdAt = "2026-01-01T00:00:00Z",
    )

    private companion object {
        val SCOPE = AuthScopeSnapshot("server", "profile", "https://silo.test", profileToken = null, accountId = "account")
        const val MONITOR = """{"id":"m1","series_id":"series","mode":"all","max_storage_bytes":0,"quality":"original","active":true,"etag":"v1"}"""

        /** An implementation for the parts this test doesn't use. */
        inline fun <reified T> notFaked(): T = Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
            error("${method.name} is not faked")
        } as T
    }
}
