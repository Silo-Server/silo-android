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
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.model.profile.Profile
import org.siloserver.silo.model.profile.UpdateProfileRequest
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.api.ProfileApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.repository.ProfileRepository
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class TvEditProfilePinTest {
    private val pinLength = UiText.Res(CommonR.string.profiles_error_pinLength)

    /** Edits a stored profile and saves. Returns the `pin` of each update that was sent, and the error shown. */
    private fun save(hasPin: Boolean, edit: (TvEditProfileViewModel) -> Unit): Pair<List<String?>, UiText?> {
        val pins = mutableListOf<String?>()
        var error: UiText? = null
        runTest {
            val main = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(main)
            val client = HttpClient(MockEngine(MockEngineConfig().apply {
                dispatcher = main
                addHandler { request ->
                    val body = if (request.url.encodedPath == "/api/v2/profiles") {
                        """{"requests_allowed_supported":true,"items":[{"id":"42","name":"Reader","has_pin":$hasPin,
                            "created_at":"2026-01-01T00:00:00Z","updated_at":"2026-01-01T00:00:00Z"}]}"""
                    } else """{"items":[]}"""
                    respond(body, headers = headersOf(HttpHeaders.ContentType, "application/json"))
                }
            }))
            try {
                val repo = object : ProfileRepository(ProfileApi(client, ApiV2Gate.Unrestricted), TokenManagerImpl()) {
                    override suspend fun updateProfile(id: String, request: UpdateProfileRequest, openedIn: Int): ApiResult<Profile> {
                        pins += request.pin
                        return ApiResult.Success(Profile(id = id, name = "Reader"))
                    }
                }
                val vm = TvEditProfileViewModel(repo, "42")
                advanceUntilIdle()
                edit(vm)
                vm.onSaveClick()
                advanceUntilIdle()
                error = vm.uiState.value.error
            } finally {
                client.close()
                Dispatchers.resetMain()
            }
        }
        return pins to error
    }

    @Test fun requiringAPinWithoutOneIsRefused() =
        assertEquals(emptyList<String?>() to pinLength, save(hasPin = false) { it.onPinToggled(true) })

    @Test fun requiringAPinSetsTheTypedOne() =
        assertEquals(listOf<String?>("1234") to null, save(hasPin = false) { it.onPinToggled(true); it.onPinChanged("1234") })

    /** What the form calls for a PIN that is typed, then cleared again. */
    @Test fun clearingATypedPinSavesWithoutOne() =
        assertEquals(listOf<String?>(null) to null, save(hasPin = false) {
            it.onPinChanged("1234")
            it.onPinToggled(true)
            it.onPinChanged("")
        })

    @Test fun anEmptyFieldKeepsTheCurrentPin() =
        assertEquals(listOf<String?>(null) to null, save(hasPin = true) { it.onPinChanged("") })

    @Test fun turningThePinOffRemovesIt() =
        assertEquals(listOf<String?>("") to null, save(hasPin = true) { it.onPinToggled(false) })
}
