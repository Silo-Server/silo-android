package org.siloserver.silo.repository

import org.siloserver.silo.model.download.DownloadRecord
import org.siloserver.silo.model.download.DownloadsListResponse
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.repository.port.DownloadDeletionPort
import org.siloserver.silo.repository.port.PendingDownloadDeletion
import io.ktor.client.HttpClient
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private fun rec(id: String, fileId: Int): DownloadRecord = DownloadRecord(
    id = id,
    contentId = "tt$fileId",
    mediaFileId = fileId,
    fileSize = 1000,
    bytesSent = 1000,
    kind = "queued",
    status = "completed",
    createdAt = "2026-06-16T00:00:00Z",
)

/** In-memory durable tombstone store standing in for the Room-backed port. */
private class FakeDeletionPort : DownloadDeletionPort {
    data class Key(val serverId: String, val accountId: String, val profileId: String, val recordId: String)
    val rows = mutableMapOf<Key, Int?>()
    override suspend fun enqueue(serverId: String, accountId: String, profileId: String, recordId: String, mediaFileId: Int?) {
        rows[Key(serverId, accountId, profileId, recordId)] = mediaFileId
    }
    override suspend fun allPendingRecordIds(): Set<String> = rows.keys.map { it.recordId }.toSet()
    override suspend fun pendingForScope(serverId: String, accountId: String, profileId: String): List<PendingDownloadDeletion> =
        rows.filterKeys { it.serverId == serverId && it.accountId == accountId && it.profileId == profileId }
            .map { (k, v) -> PendingDownloadDeletion(k.serverId, k.accountId, k.profileId, k.recordId, v) }
    override suspend fun remove(serverId: String, accountId: String, profileId: String, recordId: String) {
        rows.remove(Key(serverId, accountId, profileId, recordId))
    }
}

private object OfflineDeleteNoDevices : org.siloserver.silo.network.DeviceMetadataProvider {
    override suspend fun current(): org.siloserver.silo.network.SiloDeviceMetadata? = null
}

private class FakeApi(
    var serverList: List<DownloadRecord> = emptyList(),
    var deleteResult: (String) -> ApiResult<Unit> = { ApiResult.Success(Unit) },
    var capability: org.siloserver.silo.model.download.DownloadCapability? = null,
    private val log: MutableList<String> = mutableListOf(),
) : org.siloserver.silo.network.api.DownloadsApi(
    registry = org.siloserver.silo.network.apiv2.DownloadRegistryV2Api(HttpClient(), org.siloserver.silo.network.TokenManagerImpl(), OfflineDeleteNoDevices, org.siloserver.silo.network.apiv2.ApiV2Gate.Unrestricted),
    tokens = org.siloserver.silo.network.TokenManagerImpl(),
    creation = org.siloserver.silo.network.apiv2.DownloadCreationV2Api(HttpClient(), org.siloserver.silo.network.TokenManagerImpl(), OfflineDeleteNoDevices,
        org.siloserver.silo.network.apiv2.DownloadRegistryV2Api(HttpClient(), org.siloserver.silo.network.TokenManagerImpl(), OfflineDeleteNoDevices, org.siloserver.silo.network.apiv2.ApiV2Gate.Unrestricted), org.siloserver.silo.network.apiv2.ApiV2Gate.Unrestricted),
) {
    val deleteCalls = mutableListOf<String>()
    override suspend fun list(scope: org.siloserver.silo.network.AuthScopeSnapshot?): ApiResult<DownloadsListResponse> = ApiResult.Success(DownloadsListResponse(serverList))
    override suspend fun capability(): ApiResult<org.siloserver.silo.model.download.DownloadCapability> =
        capability?.let { ApiResult.Success(it) } ?: ApiResult.Error(404, "not_found", "no capability")
    override suspend fun delete(id: String, scope: org.siloserver.silo.network.AuthScopeSnapshot?): ApiResult<Unit> {
        deleteCalls += id
        log += "delete:$id"
        return deleteResult(id)
    }
    /** As the server does: an entry it already has for the file, or a new one. */
    override suspend fun create(request: org.siloserver.silo.model.download.DownloadRequest, scope: org.siloserver.silo.network.AuthScopeSnapshot?) =
        ApiResult.Success(serverList.firstOrNull { it.mediaFileId == request.fileId } ?: rec("new", request.fileId!!).also { serverList += it })
}

class DownloadsRepositoryOfflineDeleteTest {
    @Test fun onlyCurrentLoginTombstonesReplayOrClear() = runTest {
        val scope = org.siloserver.silo.network.AuthScopeSnapshot("s", "p", "https://example.invalid", null, identityGeneration = 0)
        val authority = org.siloserver.silo.network.DurableLoginAuthority("login", scope)
        val owners = object : org.siloserver.silo.network.DurableLoginAuthorityProvider {
            override suspend fun snapshotDurableLoginAuthority() = authority
        }
        val devices = object : org.siloserver.silo.network.DeviceMetadataProvider {
            override suspend fun current() = org.siloserver.silo.network.SiloDeviceMetadata("device", "test", "android")
        }
        val rows = mutableListOf(
            PendingDownloadDeletion("s", "", "p", "owned", 1, "login", scope.serverUrl, "device"),
            PendingDownloadDeletion("s", "", "p", "foreign", 2, "prior-login", scope.serverUrl, "device"),
            PendingDownloadDeletion("s", "", "p", "legacy", 3),
        )
        val port = object : DownloadDeletionPort {
            override suspend fun enqueue(serverId: String, accountId: String, profileId: String, recordId: String, mediaFileId: Int?) = Unit
            override suspend fun allPendingRecordIds() = rows.map { it.recordId }.toSet()
            override suspend fun pendingForScope(serverId: String, accountId: String, profileId: String) = rows.toList()
            override suspend fun remove(serverId: String, accountId: String, profileId: String, recordId: String) { rows.removeAll { it.recordId == recordId } }
        }
        val api = FakeApi(serverList = rows.mapIndexed { i, row -> rec(row.recordId, i + 1) })
        val repo = DownloadsRepository(api, port, owners, devices, org.siloserver.silo.network.DefaultIdentityTransitionBarrier())
        repo.refresh(serverId = "s", profileId = "p")
        assertEquals(listOf("owned", "owned"), api.deleteCalls)
        assertEquals(listOf("owned"), repo.pendingDeletionsForScope("s", "", "p").map { it.recordId })
        api.serverList = emptyList()
        repo.refresh(serverId = "s", profileId = "p")
        assertEquals(listOf("foreign", "legacy"), rows.map { it.recordId })
    }

    @Test
    fun `a download deleted offline and asked for again gets a new entry and the delete waits for the old file`() = runTest {
        val scope = org.siloserver.silo.network.AuthScopeSnapshot("s", "p", "https://example.invalid", null, identityGeneration = 0)
        val authority = org.siloserver.silo.network.DurableLoginAuthority("login", scope)
        val owners = object : org.siloserver.silo.network.DurableLoginAuthorityProvider {
            override suspend fun snapshotDurableLoginAuthority() = authority
        }
        val devices = object : org.siloserver.silo.network.DeviceMetadataProvider {
            override suspend fun current() = org.siloserver.silo.network.SiloDeviceMetadata("device", "test", "android")
        }
        val queued = FakeDeletionPort()
        val port = object : DownloadDeletionPort by queued {
            override suspend fun pendingForScope(serverId: String, accountId: String, profileId: String) =
                queued.pendingForScope(serverId, accountId, profileId)
                    .map { it.copy(loginId = "login", origin = scope.serverUrl, deviceId = "device") }
        }
        val api = FakeApi(serverList = listOf(rec("old", 1)))
        api.deleteResult = { id -> api.serverList = api.serverList.filterNot { it.id == id }; ApiResult.Success(Unit) }
        val cleanup = FakeCleanup(mutableListOf(), succeeds = false)
        val repo = DownloadsRepository(api, port, owners, devices, org.siloserver.silo.network.DefaultIdentityTransitionBarrier(), cleanup)
        repo.enqueueDurableDelete("s", "", "p", "old", mediaFileId = 1)

        repo.create(org.siloserver.silo.model.download.DownloadRequest(contentId = "tt1", fileId = 1))
        repo.refresh(serverId = "s", profileId = "p")

        assertEquals(listOf("new"), repo.records.first().map { it.id })
        assertEquals(setOf("old"), port.allPendingRecordIds())

        cleanup.succeeds = true
        repo.refresh(serverId = "s", profileId = "p")
        assertEquals(emptySet(), port.allPendingRecordIds())
    }

    @Test
    fun `a profile switch while saved downloads are read keeps them out of the next profile`() = runTest {
        fun login(profileId: String) = org.siloserver.silo.network.DurableLoginAuthority(
            "login", org.siloserver.silo.network.AuthScopeSnapshot("s", profileId, "https://example.invalid", null, identityGeneration = 0))
        var active = login("first")
        val owners = object : org.siloserver.silo.network.DurableLoginAuthorityProvider {
            override suspend fun snapshotDurableLoginAuthority() = active
        }
        val repo = DownloadsRepository(FakeApi(), FakeDeletionPort(), owners,
            identityTransitions = org.siloserver.silo.network.DefaultIdentityTransitionBarrier())

        val switchedDuringRead = repo.seedSaved("s", "", "first") { active = login("second"); listOf(rec("first-only", 1)) }
        val switchedBeforeRead = repo.seedSaved("s", "", "first") { listOf(rec("first-only", 1)) }

        assertEquals(emptySet(), switchedDuringRead + switchedBeforeRead)
        assertEquals(emptyList(), repo.records.first())
        assertEquals(setOf("second-own"), repo.seedSaved("s", "", "second") { listOf(rec("second-own", 2)) })
    }

    @Test
    fun `durable tombstone filters a still-present server record across a restart`() = runTest {
        val port = FakeDeletionPort()
        // Offline delete happened in a previous "session": tombstone persisted,
        // but the server still lists the record (delete never reached it).
        port.enqueue("srv1", "", "prof1", "a", 1)

        // Fresh repository instance = app restart (in-memory pendingDelete empty).
        val api = FakeApi(serverList = listOf(rec("a", 1), rec("b", 2)), deleteResult = { ApiResult.NetworkError(RuntimeException("offline")) })
        val repo = DownloadsRepository(api, port)

        repo.refresh()  // no scope → pure filter, no reconcile

        assertEquals(listOf("b"), repo.records.first().map { it.id }) // 'a' stays filtered
    }

    private val revokeAware = org.siloserver.silo.model.download.DownloadCapability(enabled = true, downloadAllowed = true, revokedRemovesLocal = true)

    private class FakeCleanup(private val log: MutableList<String>, var succeeds: Boolean) :
        org.siloserver.silo.repository.port.RevokedDownloadCleanupPort {
        override suspend fun removeLocalCopy(serverId: String, accountId: String, profileId: String, recordId: String, mediaFileId: Int): Boolean {
            log += "local:$serverId/$profileId/$recordId/$mediaFileId"
            return succeeds
        }
    }

    @Test
    fun `a revoked entry keeps its server entry until the local copy is gone`() = runTest {
        val log = mutableListOf<String>()
        val port = FakeDeletionPort()
        val cleanup = FakeCleanup(log, succeeds = false)
        val api = FakeApi(serverList = listOf(rec("gone", 2).copy(status = "revoked")), capability = revokeAware, log = log)
        val repo = DownloadsRepository(api, port, revokedCleanup = cleanup)

        repo.refresh(serverId = "s", profileId = "p")
        assertEquals(listOf("local:s/p/gone/2"), log)
        assertTrue(repo.records.first().isEmpty())

        cleanup.succeeds = true
        log.clear()
        repo.refresh(serverId = "s", profileId = "p")
        assertEquals(listOf("local:s/p/gone/2", "delete:gone", "delete:gone"), log)

        api.serverList = emptyList()
        repo.refresh(serverId = "s", profileId = "p")
        assertTrue(port.allPendingRecordIds().isEmpty())
    }

    @Test
    fun `without revoked_removes_local a revoked entry keeps its local copy`() = runTest {
        val log = mutableListOf<String>()
        val api = FakeApi(serverList = listOf(rec("gone", 2).copy(status = "revoked")),
            capability = revokeAware.copy(revokedRemovesLocal = false), log = log)
        val repo = DownloadsRepository(api, FakeDeletionPort(), revokedCleanup = FakeCleanup(log, succeeds = true))

        repo.refresh(serverId = "s", profileId = "p")

        assertTrue(log.isEmpty())
        assertEquals(listOf("gone"), repo.records.first().map { it.id })
    }
}
