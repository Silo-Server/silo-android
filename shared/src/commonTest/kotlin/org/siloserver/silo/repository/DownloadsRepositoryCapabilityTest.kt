package org.siloserver.silo.repository

import io.ktor.client.HttpClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.model.download.DownloadCapability
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.DeviceMetadataProvider
import org.siloserver.silo.network.SiloDeviceMetadata
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.api.DownloadsApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.network.apiv2.DownloadCreationV2Api
import org.siloserver.silo.network.apiv2.DownloadRegistryV2Api
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

private object CapabilityTestNoDevices : DeviceMetadataProvider {
    override suspend fun current(): SiloDeviceMetadata? = null
}

private fun capabilityRegistryStub() =
    DownloadRegistryV2Api(HttpClient(), TokenManagerImpl(), CapabilityTestNoDevices, ApiV2Gate.Unrestricted)

/** Answers each capability read when the test says so, in any order. */
private class CapabilityFake : DownloadsApi(
    registry = capabilityRegistryStub(),
    tokens = TokenManagerImpl(),
    creation = DownloadCreationV2Api(
        HttpClient(), TokenManagerImpl(), CapabilityTestNoDevices, capabilityRegistryStub(), ApiV2Gate.Unrestricted,
    ),
) {
    val reads = mutableListOf<CompletableDeferred<ApiResult<DownloadCapability>>>()

    override suspend fun capability(): ApiResult<DownloadCapability> =
        CompletableDeferred<ApiResult<DownloadCapability>>().also { reads += it }.await()

    fun answer(read: Int, allowed: Boolean) {
        reads[read].complete(ApiResult.Success(DownloadCapability(enabled = true, downloadAllowed = allowed)))
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class DownloadsRepositoryCapabilityTest {
    @Test
    fun `an access change forgets the old permission until the server answers again`() = runTest {
        val api = CapabilityFake()
        val repository = DownloadsRepository(api)
        launch { repository.refreshCapability() }
        runCurrent()
        api.answer(read = 0, allowed = true)
        runCurrent()
        launch { repository.refreshCapability() }
        runCurrent()

        launch { repository.refreshCapability(afterAccessChange = true) }
        runCurrent()
        assertNull(repository.capability.value)
        // Asked before the change, so it may describe the old permission.
        api.answer(read = 1, allowed = true)
        runCurrent()
        assertNull(repository.capability.value)

        api.reads[2].complete(ApiResult.Error(503, "unavailable", "later"))
        runCurrent()
        assertNull(repository.capability.value)

        launch { repository.refreshCapability() }
        runCurrent()
        api.answer(read = 3, allowed = false)
        runCurrent()
        assertEquals(false, repository.capability.value?.downloadAllowed)
    }
}
