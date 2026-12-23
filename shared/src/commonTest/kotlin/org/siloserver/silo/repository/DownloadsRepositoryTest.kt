package org.siloserver.silo.repository

import org.siloserver.silo.model.download.DownloadRecord
import org.siloserver.silo.model.download.DownloadsListResponse
import org.siloserver.silo.network.ApiResult
import io.ktor.client.HttpClient
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private fun stubRecord(
    id: String,
    fileId: Int,
    status: String = "queued",
): DownloadRecord = DownloadRecord(
    id = id,
    contentId = "tt$fileId",
    mediaFileId = fileId,
    fileSize = 1000,
    bytesSent = 0,
    kind = "queued",
    status = status,
    createdAt = "2026-05-24T00:00:00Z",
)

/**
 * Stand-in `DownloadsApi` for repo tests. Inherits the real class so the
 * type matches what `DownloadsRepository` expects, but overrides the
 * scope-taking suspending methods with controllable test fakes.
 */
private object RepoTestNoDevices : org.siloserver.silo.network.DeviceMetadataProvider {
    override suspend fun current(): org.siloserver.silo.network.SiloDeviceMetadata? = null
}

private open class FakeDownloadsApi(
    private val initialList: List<DownloadRecord>,
) : org.siloserver.silo.network.api.DownloadsApi(
    registry = org.siloserver.silo.network.apiv2.DownloadRegistryV2Api(HttpClient(), org.siloserver.silo.network.TokenManagerImpl(), RepoTestNoDevices, org.siloserver.silo.network.apiv2.ApiV2Gate.Unrestricted),
    tokens = org.siloserver.silo.network.TokenManagerImpl(),
    creation = org.siloserver.silo.network.apiv2.DownloadCreationV2Api(HttpClient(), org.siloserver.silo.network.TokenManagerImpl(), RepoTestNoDevices,
        org.siloserver.silo.network.apiv2.DownloadRegistryV2Api(HttpClient(), org.siloserver.silo.network.TokenManagerImpl(), RepoTestNoDevices, org.siloserver.silo.network.apiv2.ApiV2Gate.Unrestricted), org.siloserver.silo.network.apiv2.ApiV2Gate.Unrestricted),
) {

    val deleteCalls = mutableListOf<String>()

    override suspend fun list(scope: org.siloserver.silo.network.AuthScopeSnapshot?): ApiResult<DownloadsListResponse> =
        ApiResult.Success(DownloadsListResponse(initialList))

    override suspend fun delete(id: String, scope: org.siloserver.silo.network.AuthScopeSnapshot?): ApiResult<Unit> {
        deleteCalls += id
        return ApiResult.Success(Unit)
    }
}

class DownloadsRepositoryTest {

    @Test
    fun `refresh filters out pending-delete ids (ghost suppression)`() = runTest {
        // The server's first DELETE on an active record only marks cancelled,
        // so the next list() may still return it. Repo's pendingDelete set
        // must suppress it so the row doesn't ghost back into the UI.
        val ghost = stubRecord("ghost", 1, status = "downloading")
        val api = FakeDownloadsApi(initialList = listOf(ghost))
        val repo = DownloadsRepository(api)
        repo.refresh()
        assertEquals(1, repo.records.first().size)

        repo.delete("ghost")
        // Two-phase: the second DELETE is the one that drops the row.
        assertEquals(listOf("ghost", "ghost"), api.deleteCalls)
        // Even though the server still returns it, refresh filters it out.
        repo.refresh()
        assertTrue(repo.records.first().isEmpty())
    }

    @Test
    fun `refresh merge keeps disk records absent from server when caller flags them`() = runTest {
        val server = stubRecord("from-server", 1)
        val onlyOnDisk = stubRecord("disk-only", 2)
        val api = FakeDownloadsApi(initialList = listOf(server))
        val repo = DownloadsRepository(api)

        repo.seedFromSidecars(listOf(server, onlyOnDisk))
        repo.refresh(keepIdsAbsentFromServer = setOf("disk-only"))
        val ids = repo.records.first().map { it.id }.toSet()
        assertEquals(setOf("from-server", "disk-only"), ids)
    }

    @Test
    fun `delete keeps cache row when second delete call fails`() = runTest {
        // The first DELETE only cancels an active record; the row is still on
        // the server until the second DELETE confirms. If that second call
        // fails, the cache must keep the row (and not mark pending-delete) so
        // the caller keeps the bytes and surfaces the error.
        val a = stubRecord("a", 1)
        val api = object : FakeDownloadsApi(initialList = listOf(a)) {
            override suspend fun delete(id: String, scope: org.siloserver.silo.network.AuthScopeSnapshot?): ApiResult<Unit> {
                deleteCalls += id
                return if (deleteCalls.size == 1) ApiResult.Success(Unit)
                       else ApiResult.Error(code = 500, error = "server_error", message = "boom")
            }
        }
        val repo = DownloadsRepository(api)
        repo.refresh()

        val result = repo.delete("a")
        assertTrue(result is ApiResult.Error)
        assertEquals(500, result.code)
        assertEquals(listOf(a), repo.records.first())
        // Must NOT be marked pending-delete — the next refresh has to keep it.
        repo.refresh()
        assertEquals(listOf(a), repo.records.first())
    }
}
