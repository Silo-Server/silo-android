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
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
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
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.SiloDeviceMetadata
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
import java.io.File
import java.io.RandomAccessFile
import java.lang.reflect.Proxy
import java.net.URI
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull

/**
 * Starting a download and retrying a failed one, up to the job WorkManager holds
 * for it, and what that job leaves behind. A job runs only when a test calls [runJob].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class DownloadRetryTest {
    @get:Rule val tmp = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val db = Room.inMemoryDatabaseBuilder(context, SiloDatabase::class.java).allowMainThreadQueries().build()
    private val rows = DownloadMetadataStore(db)
    private val files by lazy { DownloadStorage(tmp.newFolder("filesDir")) }
    private val server = FakeRegistry()
    private val login = FakeLogin()
    /** What the server's catalog answers, by content ID. */
    private val titles = mutableMapOf<String, String>()
    private val transitions = DefaultIdentityTransitionBarrier()
    private val repository = DownloadsRepository(server, authorities = login, devices = login, identityTransitions = transitions)
    private val settings = object : PlayerSettingsStore by notFaked<PlayerSettingsStore>() {
        override val downloadsWifiOnlyFlow = flowOf(true)
    }
    private val config = Configuration.Builder().build()
    private val tasks = WorkManagerTaskExecutor(Runnable::run)

    private val enqueuer by lazy {
        val http = HttpClient(MockEngine { request ->
            val title = checkNotNull(titles[request.url.encodedPath.substringAfterLast('/')]) { "no request expected" }
            respond(title, headers = headersOf(HttpHeaders.ContentType, "application/json"))
        }) { install(ContentNegotiation) { json(SiloJson) } }
        DownloadEnqueuer(
            context = context,
            repository = repository,
            serverRegistry = object : ServerRegistry by notFaked<ServerRegistry>() {
                override val activeServerId = MutableStateFlow<String?>(SCOPE.serverId)
                override val activeAccountId = MutableStateFlow<String?>(SCOPE.accountId)
                override val accounts = MutableStateFlow(emptyList<AccountEntry>())
            },
            profileRepository = object : ProfileRepository(ProfileApi(http, ApiV2Gate.Unrestricted), TokenManagerImpl()) {
                override suspend fun getActiveProfileId() = login.profile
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
    fun `an edition without a cover of its own is saved with its book's`() = runBlocking {
        fun title(fields: String) = """{$fields,"title":"Book","cast":[],"crew":[],"subtitles":[],"versions":[]}"""
        val ownCover = "https://silo.test/own.webp"
        val bookCover = "https://silo.test/book.webp"
        titles["book"] = title(""""content_id":"book","type":"book","poster_url":"$bookCover"""")
        for ((id, own, shown) in listOf(Triple("first", ownCover, ownCover), Triple("second", "", bookCover))) {
            titles["edition"] = title(""""content_id":"edition","type":"audiobook","work_id":"book","poster_url":"$own"""")
            server.created = record(id, "ready")
            // The file can be downloaded again only once its last download is over.
            repository.records.value.forEach { repository.upsertLocal(it.copy(status = "failed")) }

            assertIs<ApiResult.Success<Unit>>(enqueuer.start("edition", FILE, "Book", DownloadQuality.Original))

            assertEquals(shown, saved().posterUrl)
        }
    }

    @Test
    fun `a job that finds another profile in use gives its owner Retry back`() = runBlocking {
        val partial = partial(100)
        save(record("old", "failed"), localUri = partial)
        server.created = record("old", "ready")
        assertIs<ApiResult.Success<Unit>>(enqueuer.retry("old", FILE, SCOPE))
        val others = saved().copy(record = record("theirs", "ready"))
        rows.writeSidecar(SCOPE.serverId, SCOPE.accountId, "second profile", others)

        login.profile = "second profile"
        assertEquals(ListenableWorker.Result.failure(), runJob("old") { error("no request expected") })

        assertEquals("failed", saved().record.status)
        assertEquals(DownloadFailure.Generic.code, saved().failureCode)
        assertEquals(others, rows.readSidecar(SCOPE.serverId, SCOPE.accountId, "second profile", FILE))

        login.profile = SCOPE.profileId
        assertIs<ApiResult.Success<Unit>>(enqueuer.retry("old", FILE, SCOPE))
        assertEquals("ready", saved().record.status)
        assertEquals(100, files.partialSize(partial))
    }

    @Test
    fun `a transfer interrupted by a profile switch continues for its owner or gives them Retry`() = runBlocking {
        for (returns in listOf(true, false)) {
            save(record("old", "failed"))
            server.created = record("old", "ready")
            assertIs<ApiResult.Success<Unit>>(enqueuer.retry("old", FILE, SCOPE))

            val interrupted = runJob("old") { login.profile = "second profile"; respond(ByteArray(1000)) }
            assertEquals(ListenableWorker.Result.retry(), interrupted)

            if (returns) login.profile = SCOPE.profileId
            val next = runJob("old") { respond(ByteArray(1000)) }
            assertEquals(if (returns) "completed" else "failed", saved().record.status)
            assertEquals(returns, next is ListenableWorker.Result.Success)
            login.profile = SCOPE.profileId
        }
    }

    @Test
    fun `an unusable partial makes room for the whole file and a usable one is continued`() = runBlocking {
        DownloadStorageLimit(context).gigabytes = 1
        val movie = DownloadStorageLimit(context).bytes
        val half = movie / 2
        val partial = partial(half)
        save(record("old", "failed"), localUri = partial)
        server.created = record("old", "ready")
        assertIs<ApiResult.Success<Unit>>(enqueuer.retry("old", FILE, SCOPE))

        // Each answer ends after 100 bytes, so the job asks again.
        val continued = runJob("old") {
            assertEquals("bytes=$half-", it.headers[HttpHeaders.Range])
            respond(ByteArray(100), HttpStatusCode.PartialContent, headersOf(HttpHeaders.ContentRange, "bytes $half-${movie - 1}/$movie"))
        }
        assertEquals(ListenableWorker.Result.retry(), continued)
        assertEquals(half + 100, files.partialSize(partial))

        val fromTheStart = runJob("old") { respond(ByteArray(100), headers = headersOf(HttpHeaders.ContentLength, "$movie")) }
        assertEquals(ListenableWorker.Result.retry(), fromTheStart)
        assertEquals(emptySet(), DownloadStorageLimit.waiting.value)
        assertEquals(100, files.partialSize(assertNotNull(saved().localUri)))
        assertEquals(100, files.totalBytesUsed())
    }

    @Test
    fun `a partial with no bytes left to fetch is published only at the size the server names`() = runBlocking {
        for ((serverSize, complete) in listOf(100 to true, 90 to false)) {
            val partial = partial(100)
            save(record("old", "failed"), localUri = partial)
            server.created = record("old", "ready")
            assertIs<ApiResult.Success<Unit>>(enqueuer.retry("old", FILE, SCOPE))

            val result = runJob("old") {
                respond(ByteArray(0), HttpStatusCode.RequestedRangeNotSatisfiable, headersOf(HttpHeaders.ContentRange, "bytes */$serverSize"))
            }

            assertEquals(complete, result is ListenableWorker.Result.Success)
            assertEquals(complete, saved().record.status == "completed")
            assertEquals(if (complete) 100L else 0L, files.totalBytesUsed())
        }
    }

    @Test
    fun `saved bytes are kept for the same entry and deleted for another`() = runBlocking {
        for ((created, kept) in listOf(record("old", "ready") to 100L, record("old", "ready", revision = 2) to 0L, record("new", "ready") to 0L)) {
            val partial = partial(100)
            save(record("old", "failed"), localUri = partial)
            server.created = created

            assertIs<ApiResult.Success<Unit>>(enqueuer.retry("old", FILE, SCOPE))

            assertEquals(kept, files.partialSize(partial), "$created")
            assertEquals(partial.takeIf { kept > 0 }, saved().localUri)
        }
    }

    @Test
    fun `a finished file that can be read again is kept`() = runBlocking {
        val file = files.prepareWrite(SCOPE.serverId, SCOPE.accountId, SCOPE.profileId, FILE, fileName = "Movie.mkv")
        file.openOutputStream().use { it.write(ByteArray(100)) }
        save(record("old", "completed"), localUri = files.completeWrite(file.uriString), failure = null)
        server.created = record("new", "ready")

        assertIs<ApiResult.Success<Unit>>(enqueuer.retry("old", FILE, SCOPE))

        assertEquals(emptyList(), server.deleted)
        assertEquals("old", saved().record.id)
        assertEquals("completed", saved().record.status)
    }

    @Test
    fun `removing a failed download keeps the one that took its place`() = runBlocking {
        save(record("old", "failed"))
        val file = files.prepareWrite(SCOPE.serverId, SCOPE.accountId, SCOPE.profileId, FILE, fileName = "Movie.mkv")
        file.openOutputStream().use { it.write(ByteArray(100)) }
        save(record("new", "completed"), localUri = files.completeWrite(file.uriString), failure = null)

        assertIs<ApiResult.Success<Unit>>(enqueuer.delete("old", FILE, SCOPE))

        assertEquals("new", saved().record.id)
        assertEquals(100, files.totalBytesUsed())
    }

    /** An unfinished file of [bytes], which take no room on the disk that runs this. */
    private fun partial(bytes: Long): String {
        val target = files.prepareWrite(SCOPE.serverId, SCOPE.accountId, SCOPE.profileId, FILE, fileName = "Movie.mkv")
        target.openOutputStream().close()
        RandomAccessFile(File(URI(target.uriString).path), "rw").use { it.setLength(bytes) }
        return target.uriString
    }

    /** Runs the job WorkManager holds for [id] as if its network had arrived; [respond] is the file route. */
    private suspend fun runJob(
        id: String,
        respond: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData,
    ): ListenableWorker.Result {
        val job = WorkManager.getInstance(context).getWorkInfosForUniqueWork(DownloadWorker.tagFor(id)).get().single()
        assertEquals(NetworkType.UNMETERED, job.constraints.requiredNetworkType)
        val saved = checkNotNull(WorkManagerImpl.getInstance(context).workDatabase.workSpecDao().getWorkSpec("${job.id}"))
        return DownloadWorker(
            appContext = context,
            params = WorkerParameters(
                job.id, saved.input, emptyList(), WorkerParameters.RuntimeExtras(), 0, 0,
                Runnable::run, Dispatchers.Unconfined, tasks, config.workerFactory,
                ProgressUpdater { _, _, _ -> Futures.immediateFuture(null) },
                ForegroundUpdater { _, _, _ -> Futures.immediateFuture(null) },
            ),
            repository = repository,
            storage = files,
            metadataStore = rows,
            httpClient = HttpClient(MockEngine { respond(it) }),
            authorities = login,
            transitions = transitions,
            devices = login,
            gate = ApiV2Gate.Unrestricted,
            settings = settings,
        ).doWork()
    }

    private suspend fun save(record: DownloadRecord, localUri: String? = null, failure: DownloadFailure? = DownloadFailure.ServerFailed) {
        repository.records.value.forEach { repository.upsertLocal(record, replacing = it.id) }
        repository.upsertLocal(record)
        rows.writeSidecar(
            SCOPE.serverId, SCOPE.accountId, SCOPE.profileId,
            DownloadSidecar(
                record = record, title = "Movie", fileName = "Movie.mkv", localUri = localUri, resumeValidator = "etag".takeIf { localUri != null },
                failureCode = failure?.code, updatedAtMs = 1,
            ),
        )
    }

    private suspend fun saved() = checkNotNull(rows.readSidecar(SCOPE.serverId, SCOPE.accountId, SCOPE.profileId, FILE))

    private fun record(id: String, status: String, revision: Int = 1) = DownloadRecord(
        id = id, contentId = "movie", mediaFileId = FILE, fileSize = 1000, bytesSent = 0, kind = "queued", status = status,
        createdAt = "2026-01-01T00:00:00Z", quality = "original", revision = revision,
    )

    private class FakeRegistry(registry: DownloadRegistryV2Api = registry()) : DownloadsApi(
        registry = registry,
        tokens = TokenManagerImpl(),
        creation = DownloadCreationV2Api(offline(), TokenManagerImpl(), FakeLogin(), registry, ApiV2Gate.Unrestricted),
    ) {
        lateinit var created: DownloadRecord
        val deleted = mutableListOf<String>()

        override suspend fun create(request: DownloadRequest, scope: AuthScopeSnapshot?) = ApiResult.Success(created)

        override suspend fun delete(id: String, scope: AuthScopeSnapshot?): ApiResult<Unit> {
            deleted += id
            return ApiResult.Success(Unit)
        }
    }

    private class FakeLogin : DurableLoginAuthorityProvider, DeviceMetadataProvider {
        var profile = SCOPE.profileId

        override suspend fun snapshotDurableLoginAuthority() = DurableLoginAuthority(
            "sign-in", AuthScopeSnapshot(SCOPE.serverId, profile, "https://silo.test", profileToken = null, accountId = SCOPE.accountId),
        )

        override suspend fun current() = SiloDeviceMetadata(id = "device", name = "Phone", platform = "android")
    }

    private companion object {
        const val FILE = 42
        val SCOPE = DownloadEnqueuer.CancelScope("server", "profile", "account")

        fun offline() = HttpClient(MockEngine { error("no request expected") })
        fun registry() = DownloadRegistryV2Api(offline(), TokenManagerImpl(), FakeLogin(), ApiV2Gate.Unrestricted)

        /** An implementation for the parts a test doesn't use. */
        inline fun <reified T> notFaked(): T = Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
            error("${method.name} is not faked")
        } as T
    }
}
