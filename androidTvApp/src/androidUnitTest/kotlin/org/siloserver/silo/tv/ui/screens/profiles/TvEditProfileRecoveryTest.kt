package org.siloserver.silo.tv.ui.screens.profiles

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.siloserver.silo.model.profile.Profile
import org.siloserver.silo.model.profile.UpdateProfileRequest
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.api.ProfileApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.repository.ProfileRepository
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class TvEditProfileRecoveryTest {
    @Test
    fun lostReplyRequiresFreshLimitsBeforeAReversalCanBeSaved() = runTest {
        val main = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(main)
        var allowed = false
        val writes = mutableListOf<Boolean?>()
        val client = HttpClient(MockEngine(MockEngineConfig().apply {
            dispatcher = main
            addHandler { request ->
                val body = if (request.url.encodedPath == "/api/v2/profiles") {
                    """{"requests_allowed_supported":true,"items":[{"id":"42","name":"Reader","requests_allowed":$allowed,
                        "created_at":"2026-01-01T00:00:00Z","updated_at":"2026-01-01T00:00:00Z"}]}"""
                } else """{"items":[]}"""
                respond(body, headers = headersOf(HttpHeaders.ContentType, "application/json"))
            }
        }))
        try {
            val repo = object : ProfileRepository(ProfileApi(client, ApiV2Gate.Unrestricted), TokenManagerImpl()) {
                override suspend fun updateProfile(id: String, request: UpdateProfileRequest, openedIn: Int): ApiResult<Profile> {
                    writes += request.requestsAllowed
                    request.requestsAllowed?.let { allowed = it }
                    return if (writes.size == 1) ApiResult.NetworkError(IOException("reply lost"))
                    else ApiResult.Success(Profile(id = id, name = "Reader", requestsAllowed = allowed))
                }
            }
            val vm = TvEditProfileViewModel(repo, "42")
            advanceUntilIdle()
            vm.onRequestsAllowedToggled(true)
            vm.onPinToggled(true)
            vm.onPinChanged("1234")
            vm.onSaveClick()
            advanceUntilIdle()
            vm.onSaveClick()
            advanceUntilIdle()
            assertEquals(listOf<Boolean?>(true), writes)
            vm.loadProfile()
            advanceUntilIdle()
            assertTrue(vm.uiState.value.access.requestsAllowed)
            assertEquals("", vm.uiState.value.pin)
            vm.onRequestsAllowedToggled(false)
            vm.onSaveClick()
            advanceUntilIdle()
            assertEquals(listOf<Boolean?>(true, false), writes)
            assertTrue(vm.uiState.value.saveSuccess)
        } finally {
            client.close()
            Dispatchers.resetMain()
        }
    }
}
