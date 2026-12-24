package org.siloserver.silo.android.ui.screens.profiles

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
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.common.ui.components.FarmAvatar
import org.siloserver.silo.model.profile.Profile
import org.siloserver.silo.model.profile.UpdateProfileRequest
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.api.ProfileApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.repository.ProfileRepository
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class EditProfilePhotoSaveTest {
    /** Opens a limited profile, picks a photo, applies [edit] and saves. Returns the writes, in order. */
    private fun save(edit: (EditProfileViewModel) -> Unit): List<String> {
        val writes = mutableListOf<String>()
        runTest {
            val main = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(main)
            val client = HttpClient(MockEngine(MockEngineConfig().apply {
                dispatcher = main
                addHandler { request ->
                    val body = if (request.url.encodedPath == "/api/v2/profiles") {
                        """{"requests_allowed_supported":true,"avatar_upload_enabled":true,"items":[{"id":"42","name":"Reader",
                            "avatar":"preset:farm-cow","has_pin":true,"max_content_rating":"PG","quality_preference":"720p","subtitle_mode":"off",
                            "library_restrictions_enabled":true,"allowed_library_ids":["3"],"requests_allowed":false,
                            "created_at":"2026-01-01T00:00:00Z","updated_at":"2026-01-01T00:00:00Z"}]}"""
                    } else """{"items":[]}"""
                    respond(body, headers = headersOf(HttpHeaders.ContentType, "application/json"))
                }
            }))
            try {
                val repo = object : ProfileRepository(ProfileApi(client, ApiV2Gate.Unrestricted), TokenManagerImpl()) {
                    override suspend fun uploadAvatar(id: String, jpeg: ByteArray, openedIn: Int): ApiResult<Profile> {
                        writes += "photo"
                        return ApiResult.Success(Profile(id = id, name = "Reader", avatar = "upload:new"))
                    }

                    override suspend fun updateProfile(id: String, request: UpdateProfileRequest, openedIn: Int): ApiResult<Profile> {
                        writes += "update ${request.name} avatar=${request.avatar}"
                        return ApiResult.Success(Profile(id = id, name = "Reader"))
                    }
                }
                val vm = EditProfileViewModel(repo)
                vm.loadProfile("42")
                advanceUntilIdle()
                vm.onPhotoPicked { byteArrayOf(1) }
                advanceUntilIdle()
                edit(vm)
                vm.onSaveClick()
                advanceUntilIdle()
                assertTrue(vm.uiState.value.saveSuccess)
            } finally {
                client.close()
                Dispatchers.resetMain()
            }
        }
        return writes
    }

    // An update would write the form's copy of the profile over changes made elsewhere since it opened.
    @Test fun aPhotoAloneIsTheOnlyWrite() = assertEquals(listOf("photo"), save { })

    @Test fun aPhotoWithAnotherChangeSavesBoth() =
        assertEquals(listOf("photo", "update Bookworm avatar=null"), save { it.onNameChanged("Bookworm") })

    // The drawing's link is signed and expires, so only its reference may be stored.
    @Test fun aDrawingInsteadOfThePhotoSavesItsReference() = assertEquals(
        listOf("update Reader avatar=preset:farm-hen"),
        save { it.onAvatarSelected(FarmAvatar("farm-hen", UiText.Raw("Hen"), "/api/v2/profile-avatars/farm-hen.0a.png?sig=a")) },
    )

    @Test fun initialsInsteadOfThePhotoClearTheAvatar() =
        assertEquals(listOf("update Reader avatar="), save { it.onAvatarSelected(null) })
}
