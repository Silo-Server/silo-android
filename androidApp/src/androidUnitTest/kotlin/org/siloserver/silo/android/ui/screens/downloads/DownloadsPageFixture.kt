package org.siloserver.silo.android.ui.screens.downloads

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.rules.TemporaryFolder
import org.siloserver.silo.common.data.db.SiloDatabase
import org.siloserver.silo.common.downloads.DownloadEnqueuer
import org.siloserver.silo.common.downloads.DownloadMetadataStore
import org.siloserver.silo.common.downloads.DownloadStorage
import org.siloserver.silo.common.downloads.DownloadWaitReasons
import org.siloserver.silo.common.downloads.LegacyDownloadImporter
import org.siloserver.silo.common.downloads.RevokedDownloadCleanup
import org.siloserver.silo.common.downloads.SeriesMonitorOverview
import org.siloserver.silo.common.downloads.SeriesMonitors
import org.siloserver.silo.common.downloads.WatchedEpisodeFiles
import org.siloserver.silo.common.settings.PlayerSettingsStore
import org.siloserver.silo.model.download.DownloadMediaType
import org.siloserver.silo.model.download.DownloadRecord
import org.siloserver.silo.model.download.DownloadSidecar
import org.siloserver.silo.model.download.DownloadStatus
import org.siloserver.silo.model.download.DownloadsListResponse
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
import org.siloserver.silo.network.api.DefaultCalendarApi
import org.siloserver.silo.network.api.DownloadsApi
import org.siloserver.silo.network.api.ProfileApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.network.apiv2.DownloadCreationV2Api
import org.siloserver.silo.network.apiv2.DownloadMonitorV2Api
import org.siloserver.silo.network.apiv2.DownloadRegistryV2Api
import org.siloserver.silo.network.apiv2.WatchProgressV2Api
import org.siloserver.silo.repository.CalendarRepository
import org.siloserver.silo.repository.CatalogRepository
import org.siloserver.silo.repository.DownloadsRepository
import org.siloserver.silo.repository.ProfileRepository
import org.siloserver.silo.repository.port.LocalContentState
import org.siloserver.silo.repository.port.NoOpUserItemStatePort
import org.siloserver.silo.repository.port.UserItemStatePort
import java.io.IOException
import java.lang.reflect.Proxy

/**
 * The real Downloads view model over an in-memory database and a temporary
 * folder, with no server to reach. Runs under Robolectric.
 */
internal class DownloadsPageFixture(
    private val tmp: TemporaryFolder,
    val repository: DownloadsRepository = DownloadsRepository(OfflineDownloadsApi),
    private val activeProfile: () -> String = { PROFILE },
    /** Runs when the page reads what was watched, between its first read of the saved downloads and sharing them. */
    private val onReadWatched: () -> Unit = {},
) {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val db = Room.inMemoryDatabaseBuilder(context, SiloDatabase::class.java).allowMainThreadQueries().build()
    private val storage = DownloadStorage(tmp.newFolder())
    private val metadata = DownloadMetadataStore(db)

    init {
        if (!WorkManager.isInitialized()) WorkManager.initialize(context, Configuration.Builder().build())
        // The first read of a process waits for older data to be adopted; let that pass here.
        runBlocking { metadata.listAllSidecarsWithScope() }
    }

    fun close() = db.close()

    fun save(download: DownloadSidecar, profile: String = PROFILE) =
        runBlocking { metadata.writeSidecar(SERVER, ACCOUNT, profile, download) }

    /** What the download worker leaves behind: the file, the finished row, then the shared record. */
    fun finish(download: DownloadSidecar) {
        val target = storage.prepareWrite(SERVER, ACCOUNT, PROFILE, download.record.mediaFileId, container = "mkv")
        target.openOutputStream().use { it.write(ByteArray(FILE_BYTES)) }
        storage.completeWrite(target.uriString)
        val record = download.record.copy(status = DownloadStatus.Completed.wire, bytesSent = FILE_BYTES.toLong())
        save(download.copy(record = record))
        repository.upsertLocal(record)
    }

    /** Whether both the file and its row are still there. */
    fun isSaved(download: DownloadSidecar): Boolean = storage.exists(SERVER, ACCOUNT, PROFILE, download.record.mediaFileId) &&
        runBlocking { metadata.readSidecar(SERVER, ACCOUNT, PROFILE, download.record.mediaFileId) } != null

    private val client = HttpClient(offline())
    private val servers = idle<ServerRegistry>(
        "getActiveServerId" to MutableStateFlow(SERVER),
        "getActiveAccountId" to MutableStateFlow(ACCOUNT),
        "getActiveEntry" to MutableStateFlow(null),
    )
    private val catalog = CatalogRepository(CatalogApi(client))
    private val settings = idle<PlayerSettingsStore>()
    private val profiles = object : ProfileRepository(ProfileApi(client, ApiV2Gate.Unrestricted), TokenManagerImpl()) {
        override suspend fun getActiveProfileId() = activeProfile()
    }
    private val enqueuer = DownloadEnqueuer(context, repository, servers, profiles, settings, catalog, storage, metadata)

    /** The page's monitored series, of which there are none. */
    fun monitoredSeries(): MonitoredSeriesViewModel {
        val monitors = SeriesMonitors(
            api = DownloadMonitorV2Api(client, TokenManagerImpl(), NoDevice, ApiV2Gate.Unrestricted),
            db = db, downloads = repository, metadata = metadata, enqueuer = enqueuer, catalog = catalog, settings = settings, registry = servers,
            watched = WatchedEpisodeFiles(db, metadata, storage), localCopies = RevokedDownloadCleanup(context, storage, metadata),
            authorities = object : DurableLoginAuthorityProvider {
                override suspend fun snapshotDurableLoginAuthority(): DurableLoginAuthority? = null
            },
            transitions = DefaultIdentityTransitionBarrier(),
            isMetered = { false }, onEpisodesQueued = { _, _ -> }, requestSync = {},
        )
        val waits = DownloadWaitReasons.create(context)
        return MonitoredSeriesViewModel(
            monitors,
            SeriesMonitorOverview(monitors, db, repository, waits, CalendarRepository(DefaultCalendarApi(client, TokenManagerImpl(), ApiV2Gate.Unrestricted)), catalog, servers),
        )
    }

    fun viewModel(): DownloadsViewModel {
        return DownloadsViewModel(
            repository = repository,
            storage = storage,
            metadataStore = metadata,
            serverRegistry = servers,
            profileRepository = profiles,
            downloadEnqueuer = enqueuer,
            legacyImporter = LegacyDownloadImporter(tmp.newFolder(), db),
            userItemStatePort = object : UserItemStatePort by NoOpUserItemStatePort {
                override suspend fun localContentStates(contentIds: List<String>): Map<String, LocalContentState> {
                    onReadWatched()
                    return emptyMap()
                }
            },
            playerSettingsStore = settings,
            catalogRepository = catalog,
            watchProgress = WatchProgressV2Api(client, TokenManagerImpl(), ApiV2Gate.Unrestricted),
        )
    }

    /** A part the page needs and these tests don't: it answers [values], or nothing. A function in [values] is called. */
    private inline fun <reified T> idle(vararg values: Pair<String, Any>): T {
        val answers = mapOf(*values)
        return Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
            when (val answer = answers[method.name]) {
                null -> if (Flow::class.java.isAssignableFrom(method.returnType)) emptyFlow<Any>() else Unit
                is Function0<*> -> answer()
                else -> answer
            }
        } as T
    }

    companion object {
        const val SERVER = "server"
        const val ACCOUNT = "account"
        const val PROFILE = "profile"
        private const val FILE_BYTES = 16

        /** A download that is still running. */
        fun running(id: Int, type: DownloadMediaType, title: String, updatedAtMs: Long = 1) = DownloadSidecar(
            record = DownloadRecord(
                id = "record-$id",
                contentId = "item-$id",
                mediaFileId = id,
                fileSize = FILE_BYTES.toLong(),
                bytesSent = FILE_BYTES / 2L,
                kind = "managed",
                status = DownloadStatus.Downloading.wire,
                createdAt = "2026-01-01T00:00:00Z",
            ),
            title = title,
            mediaType = type.wire,
            updatedAtMs = updatedAtMs,
        )
    }
}

private object NoDevice : DeviceMetadataProvider {
    override suspend fun current(): SiloDeviceMetadata? = null
}

private fun offline() = MockEngine { throw IOException("offline") }

private fun offlineRegistry() = DownloadRegistryV2Api(HttpClient(offline()), TokenManagerImpl(), NoDevice, ApiV2Gate.Unrestricted)

internal object OfflineDownloadsApi : DownloadsApi(
    registry = offlineRegistry(),
    tokens = TokenManagerImpl(),
    creation = DownloadCreationV2Api(HttpClient(offline()), TokenManagerImpl(), NoDevice, offlineRegistry(), ApiV2Gate.Unrestricted),
) {
    override suspend fun list(scope: AuthScopeSnapshot?): ApiResult<DownloadsListResponse> = ApiResult.NetworkError(IOException("offline"))

    override suspend fun delete(id: String, scope: AuthScopeSnapshot?): ApiResult<Unit> = ApiResult.NetworkError(IOException("offline"))
}
