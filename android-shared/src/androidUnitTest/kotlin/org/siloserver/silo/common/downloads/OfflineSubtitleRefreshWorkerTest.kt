package org.siloserver.silo.common.downloads

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.defaultRequest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.siloserver.silo.common.data.db.SiloDatabase
import org.siloserver.silo.model.download.DownloadRecord
import org.siloserver.silo.model.download.DownloadSidecar
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.DefaultIdentityTransitionBarrier
import org.siloserver.silo.network.DurableLoginAuthority
import org.siloserver.silo.network.DurableLoginAuthorityProvider
import org.siloserver.silo.network.IdentityTransitionKind
import org.siloserver.silo.network.apiv2.ApiV2Gate

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class OfflineSubtitleRefreshWorkerTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val db = Room.inMemoryDatabaseBuilder(context, SiloDatabase::class.java).allowMainThreadQueries().build()

    @AfterTest
    fun tearDown() = db.close()

    /** The token store's order: its own lock, then the identity lock. */
    private class Login(private val barrier: DefaultIdentityTransitionBarrier) : DurableLoginAuthorityProvider {
        private val lock = Mutex()
        private var reads = 0
        private val authority = DurableLoginAuthority(
            "login",
            AuthScopeSnapshot("srv", "prof", "https://silo.example", null, accountId = "acct"),
        )

        override suspend fun snapshotDurableLoginAuthority(): DurableLoginAuthority {
            // The second read is the check before the saved files are replaced.
            if (++reads == 2) signOut()
            return lock.withLock { authority }
        }

        private suspend fun signOut() {
            val holdsLogin = CompletableDeferred<Unit>()
            CoroutineScope(Dispatchers.Default).launch {
                lock.withLock {
                    holdsLogin.complete(Unit)
                    barrier.changing(IdentityTransitionKind.SIGN_OUT) {}
                }
            }
            holdsLogin.await()
        }
    }

    @Test
    fun aRefreshDuringSignOutLetsBothFinishAndKeepsTheSavedSubtitle() = runBlocking {
        var revision = "r1"
        val client = HttpClient(
            MockEngine { request ->
                if (request.url.encodedPath.endsWith("/manifest")) {
                    respond(
                        """{"subtitles": [{"language": "en", "format": "srt",
                           "fetch_url": "/api/v2/downloads/dl_1/subtitles/downloaded:7", "revision": "$revision"}]}""",
                    )
                } else {
                    respond("1\n00:00:42,148 --> 00:00:44,517\n$revision\n")
                }
            },
        ) {
            install(HttpTimeout)
            defaultRequest { url("https://silo.example/") }
        }
        val storage = DownloadStorage(tmp.newFolder("filesDir"))
        val saved = assertNotNull(OfflineTrackAssetFetcher(client, storage).fetch("dl_1", "srv", "acct", "prof", 42) {}).tracks
        val metadata = DownloadMetadataStore(db)
        metadata.writeSidecar(
            "srv", "acct", "prof",
            DownloadSidecar(
                record = DownloadRecord(
                    id = "dl_1", contentId = "movie", mediaFileId = 42, fileSize = 1, bytesSent = 1,
                    kind = "queued", status = "completed", createdAt = "2026-05-24T00:00:00Z",
                ),
                title = "Movie",
                offlineTracks = saved,
                updatedAtMs = 1L,
            ),
        )
        revision = "r2"
        val barrier = DefaultIdentityTransitionBarrier()
        val login = Login(barrier)
        WorkManager.initialize(
            context,
            Configuration.Builder().setWorkerFactory(object : WorkerFactory() {
                override fun createWorker(appContext: Context, workerClassName: String, workerParameters: WorkerParameters): ListenableWorker =
                    OfflineSubtitleRefreshWorker(
                        appContext, workerParameters, metadata, storage, client, login, barrier, ApiV2Gate.Unrestricted,
                    )
            }).build(),
        )
        val work = OneTimeWorkRequestBuilder<OfflineSubtitleRefreshWorker>().build()
        val manager = WorkManager.getInstance(context)
        manager.enqueue(work)

        withTimeout(10_000) {
            while (manager.getWorkInfoById(work.id).get()?.state != WorkInfo.State.SUCCEEDED) {
                // WorkManager starts the worker on the main thread, which is this one.
                shadowOf(Looper.getMainLooper()).idle()
                delay(20)
            }
            // Takes the identity lock, so it also shows sign-out let go of it.
            assertEquals(1L, barrier.withCurrentGeneration(1L) { barrier.generation.value })
        }
        assertEquals(saved, metadata.readSidecar("srv", "acct", "prof", 42)?.offlineTracks)
        client.close()
    }
}
