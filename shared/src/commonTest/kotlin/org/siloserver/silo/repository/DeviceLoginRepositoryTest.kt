package org.siloserver.silo.repository

import org.siloserver.silo.model.auth.DeviceLoginPollResponse
import org.siloserver.silo.model.auth.DeviceLoginStartResponse
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.api.DeviceLoginApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class DeviceLoginRepositoryTest {

    private fun session() = DeviceLoginStartResponse(
        deviceCode = "DEV_CODE_123",
        userCode = "ABCD-1234",
        matchCode = "M1",
        verificationUri = "https://silo.example/device",
        verificationUriComplete = "https://silo.example/device?token=t1",
        expiresAt = "2099-01-01T00:00:00Z",
        expiresIn = 600,
        interval = 1,  // small for tests
        deviceName = "Shield",
        devicePlatform = "androidtv",
    )

    @Test
    fun `pending status keeps polling until approved`() = runTest(UnconfinedTestDispatcher()) {
        var pollCount = 0
        val api = object : DeviceLoginApi {
            override suspend fun startDeviceLogin(deviceName: String?, devicePlatform: String?) =
                ApiResult.Success(session())
            override suspend fun pollDeviceLogin(deviceCode: String): ApiResult<DeviceLoginPollResponse> {
                pollCount++
                return if (pollCount < 3) {
                    ApiResult.Success(DeviceLoginPollResponse(status = "pending"))
                } else {
                    ApiResult.Success(
                        DeviceLoginPollResponse(
                            status = "approved",
                            accessToken = "at",
                            refreshToken = "rt",
                        )
                    )
                }
            }
            override suspend fun lookupDeviceLogin(token: String?, code: String?) =
                error("unreachable")
            override suspend fun approveDeviceLogin(token: String?, code: String?) =
                error("unreachable")
            override suspend fun denyDeviceLogin(token: String?, code: String?) =
                error("unreachable")
        }
        val repo = DeviceLoginRepository(api)
        repo.begin("d", "p")
        assertIs<DeviceLoginRepository.DeviceLoginState.Approved>(repo.state.value)
        assertTrue(pollCount >= 3)
    }

    @Test
    fun `persistent network errors stop at the local deadline with backoff`() = runTest {
        val pollTimes = mutableListOf<Long>()
        val api = object : DeviceLoginApi {
            override suspend fun startDeviceLogin(deviceName: String?, devicePlatform: String?) =
                ApiResult.Success(session().copy(expiresIn = 120, interval = 1))
            override suspend fun pollDeviceLogin(deviceCode: String): ApiResult<DeviceLoginPollResponse> {
                pollTimes += testScheduler.currentTime
                return ApiResult.NetworkError(RuntimeException("offline"))
            }
            override suspend fun lookupDeviceLogin(token: String?, code: String?) = error("unreachable")
            override suspend fun approveDeviceLogin(token: String?, code: String?) = error("unreachable")
            override suspend fun denyDeviceLogin(token: String?, code: String?) = error("unreachable")
        }
        val repo = DeviceLoginRepository(api, clock = DeviceLoginClock { testScheduler.currentTime })
        repo.begin("d", "p")
        val state = repo.state.value
        assertIs<DeviceLoginRepository.DeviceLoginState.Failed>(state)
        assertEquals(DeviceLoginRepository.FailureReason.Expired, state.reason)
        assertTrue(testScheduler.currentTime <= 120_000L, "must not poll past the local deadline")
        val gaps = pollTimes.zipWithNext { a, b -> b - a }
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 30_000L), gaps.take(6))
    }
}
