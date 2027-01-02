package org.siloserver.silo.common.downloads

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ForegroundUpdater
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.ProgressUpdater
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.impl.WorkDatabase
import androidx.work.impl.WorkManagerImpl
import androidx.work.impl.schedulers
import androidx.work.impl.utils.taskexecutor.WorkManagerTaskExecutor
import com.google.common.util.concurrent.Futures
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respondError
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.defaultRequest
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.common.data.db.SiloDatabase
import org.siloserver.silo.common.settings.PlayerSettingsStore
import org.siloserver.silo.model.download.DownloadQuality
import org.siloserver.silo.model.download.DownloadRecord
import org.siloserver.silo.model.download.DownloadRequest
import org.siloserver.silo.model.download.DownloadSidecar
import org.siloserver.silo.model.server.AccountEntry
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.DefaultIdentityTransitionBarrier
import org.siloserver.silo.network.DeviceMetadataProvider
import org.siloserver.silo.network.DurableLoginAuthority
import org.siloserver.silo.network.DurableLoginAuthorityProvider
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.network.SiloDeviceMetadata
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.api.CatalogApi
import org.siloserver.silo.network.api.DownloadsApi
import org.siloserver.silo.network.api.ProfileApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.network.apiv2.DownloadCreationV2Api
import org.siloserver.silo.network.apiv2.DownloadRegistryV2Api
import org.siloserver.silo.network.createPlatformHttpClient
import org.siloserver.silo.repository.CatalogRepository
import org.siloserver.silo.repository.DownloadsRepository
import org.siloserver.silo.repository.ProfileRepository
import java.lang.reflect.Proxy
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The "Wi-Fi only" setting changed for downloads that are running or waiting. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class DownloadNetworkRuleTest {
    @get:Rule val tmp = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val config = Configuration.Builder().build()
    private val tasks = WorkManagerTaskExecutor(Runnable::run)
    private val db = Room.inMemoryDatabaseBuilder(context, SiloDatabase::class.java).allowMainThreadQueries().build()
    private val rows = DownloadMetadataStore(db)
    private val files by lazy { DownloadStorage(tmp.newFolder("filesDir")) }

    private val wifiOnly = MutableStateFlow(true)
    private val settings = object : PlayerSettingsStore by notFaked<PlayerSettingsStore>() {
        override val downloadsWifiOnlyFlow = wifiOnly
    }
    private val login = FakeLogin()
    private val enqueuer by lazy {
        val transitions = DefaultIdentityTransitionBarrier()
        val http = HttpClient(MockEngine { respondError(HttpStatusCode.NotFound) })
        DownloadEnqueuer(
            context = context,
            repository = DownloadsRepository(FakeRegistry(), authorities = login, devices = login, identityTransitions = transitions),
            serverRegistry = object : ServerRegistry by notFaked<ServerRegistry>() {
                override val activeServerId = MutableStateFlow<String?>(SCOPE.serverId)
                override val activeAccountId = MutableStateFlow<String?>(SCOPE.accountId)
                override val accounts = MutableStateFlow(emptyList<AccountEntry>())
            },
            profileRepository = object : ProfileRepository(ProfileApi(http, ApiV2Gate.Unrestricted), TokenManagerImpl()) {
                override suspend fun getActiveProfileId() = SCOPE.profileId
            },
            playerSettingsStore = settings,
            catalogRepository = CatalogRepository(CatalogApi(http)),
            storage = files,
            metadataStore = rows,
            authorities = login,
            transitions = transitions,
            devices = login,
        )
    }

    /** Real job storage, with nothing that runs the jobs. */
    @BeforeTest
    fun startWorkManager() = WorkManagerImpl.setDelegate(
        WorkManagerImpl(
            context, config, tasks,
            WorkDatabase.create(context, tasks.serialTaskExecutor, config.clock, true),
            schedulersCreator = schedulers(),
        ),
    )

    @AfterTest
    fun tearDown() {
        WorkManagerImpl.setDelegate(null)
        db.close()
    }

    @Test
    fun `a transfer on any network stops for Wi-Fi only and keeps its bytes`() = runBlocking {
        rows.writeSidecar(SCOPE.serverId, SCOPE.accountId, SCOPE.profileId, DownloadSidecar(record = RECORD, title = "Movie", updatedAtMs = 1))
        wifiOnly.value = false

        MockWebServer().use { server ->
            // Slow enough that the setting changes long before the last byte.
            server.enqueue(MockResponse().setBody(Buffer().write(ByteArray(MOVIE_BYTES))).throttleBody(MOVIE_BYTES / 20L, 250, TimeUnit.MILLISECONDS))
            val http = createPlatformHttpClient().config {
                install(HttpTimeout)
                defaultRequest { url(server.url("/").toString()) }
            }

            assertEquals(ListenableWorker.Result.retry(), worker(http, onProgress = { wifiOnly.value = true }).doWork())
        }
        val row = checkNotNull(rows.readSidecar(SCOPE.serverId, SCOPE.accountId, SCOPE.profileId, FILE))
        val kept = files.partialSize(checkNotNull(row.localUri))
        assertTrue(kept in 1 until MOVIE_BYTES, "$kept")
    }

    @Test
    fun `a job follows the setting only for the sign-in that queued it`() = runBlocking {
        enqueue()
        wifiOnly.value = false

        login.id = "second sign-in"
        enqueuer.applyNetworkRule(SCOPE)
        assertEquals(NetworkType.UNMETERED, jobRule())

        login.id = "first sign-in"
        enqueuer.applyNetworkRule(SCOPE)
        assertEquals(NetworkType.CONNECTED, jobRule())
    }

    private suspend fun enqueue() = assertIs<ApiResult.Success<Unit>>(enqueuer.start("movie", FILE, "Movie", DownloadQuality.Original))

    private fun jobRule() = WorkManager.getInstance(context).getWorkInfosForUniqueWork(DownloadWorker.tagFor(ID)).get()
        .single().constraints.requiredNetworkType

    private fun worker(http: HttpClient, onProgress: () -> Unit): DownloadWorker {
        val request = DownloadWorker.request(
            downloadId = ID, fileId = FILE, serverId = SCOPE.serverId, accountId = SCOPE.accountId, profileId = SCOPE.profileId,
            fileName = "Movie.mkv", container = "mkv", mediaType = "movie", displayTitle = "Movie", wifiOnly = false, revision = 1,
        )
        return DownloadWorker(
            appContext = context,
            params = WorkerParameters(
                UUID.randomUUID(), request.workSpec.input, emptyList(), WorkerParameters.RuntimeExtras(), 0, 0,
                Runnable::run, Dispatchers.Unconfined, tasks, config.workerFactory,
                ProgressUpdater { _, _, _ -> onProgress(); Futures.immediateFuture(null) },
                ForegroundUpdater { _, _, _ -> Futures.immediateFuture(null) },
            ),
            repository = DownloadsRepository(FakeRegistry()),
            storage = files,
            metadataStore = rows,
            httpClient = http,
            gate = ApiV2Gate.Unrestricted,
            settings = settings,
        )
    }

    private class FakeLogin : DurableLoginAuthorityProvider, DeviceMetadataProvider {
        var id = "first sign-in"

        override suspend fun snapshotDurableLoginAuthority() = DurableLoginAuthority(
            id, AuthScopeSnapshot(SCOPE.serverId, SCOPE.profileId, "https://silo.test", profileToken = null, accountId = SCOPE.accountId),
        )

        override suspend fun current() = SiloDeviceMetadata(id = "device", name = "Phone", platform = "android")
    }

    private class FakeRegistry(registry: DownloadRegistryV2Api = registry()) : DownloadsApi(
        registry = registry,
        tokens = TokenManagerImpl(),
        creation = DownloadCreationV2Api(offline(), TokenManagerImpl(), FakeLogin(), registry, ApiV2Gate.Unrestricted),
    ) {
        override suspend fun create(request: DownloadRequest, scope: AuthScopeSnapshot?) = ApiResult.Success(RECORD)
    }

    private companion object {
        const val ID = "download"
        const val FILE = 42
        const val MOVIE_BYTES = 4_000_000
        val SCOPE = DownloadEnqueuer.CancelScope("server", "profile", "account")
        val RECORD = DownloadRecord(
            id = ID, contentId = "movie", mediaFileId = FILE, fileSize = MOVIE_BYTES.toLong(), bytesSent = 0, kind = "queued", status = "ready",
            createdAt = "2026-01-01T00:00:00Z", quality = "original", revision = 1,
        )

        fun offline() = HttpClient(MockEngine { error("no request expected") })
        fun registry() = DownloadRegistryV2Api(offline(), TokenManagerImpl(), FakeLogin(), ApiV2Gate.Unrestricted)

        /** An implementation for the parts a test doesn't use. */
        inline fun <reified T> notFaked(): T = Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
            error("${method.name} is not faked")
        } as T
    }
}
