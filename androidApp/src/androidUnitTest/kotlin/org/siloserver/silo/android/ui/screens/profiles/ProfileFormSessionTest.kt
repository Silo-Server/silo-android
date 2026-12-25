package org.siloserver.silo.android.ui.screens.profiles

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.siloserver.silo.model.profile.Profile
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.api.ProfileApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.repository.ProfileRepository
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

@OptIn(ExperimentalCoroutinesApi::class)
class ProfileFormSessionTest {
    /**
     * After a return the open profile may be the primary one, and somebody else
     * may have unlocked manage mode again. An old form must save as neither.
     */
    @Test
    fun aFormSavesOnlyInTheManagementSessionItWasOpenedIn() = runTest {
        val main = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(main)
        val writes = mutableListOf<HttpMethod>()
        val client = HttpClient(MockEngine(MockEngineConfig().apply {
            dispatcher = main
            addHandler { request ->
                val list = request.method == HttpMethod.Get
                if (!list) writes += request.method
                val body = when {
                    !list -> PROFILE
                    request.url.encodedPath == "/api/v2/profiles" -> """{"requests_allowed_supported":true,"items":[$PROFILE]}"""
                    else -> """{"items":[]}"""
                }
                respond(
                    body,
                    status = if (request.method == HttpMethod.Post) HttpStatusCode.Created else HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json"),
                )
            }
        })) { install(ContentNegotiation) { json(SiloJson) } }
        try {
            val tokens = TokenManagerImpl().apply { setProfileIdentity("1", null) }
            val repository = ProfileRepository(ProfileApi(client, ApiV2Gate.Unrestricted), tokens)
            val primary = Profile(id = "1", name = "Parent", isPrimary = true)
            val management = repository.householdManagement
            suspend fun openForms(): Pair<CreateProfileViewModel, EditProfileViewModel> {
                val create = CreateProfileViewModel(repository)
                val edit = EditProfileViewModel(repository).apply { loadProfile("42") }
                advanceUntilIdle()
                create.onNameChanged("New")
                edit.onNameChanged("Renamed")
                return create to edit
            }

            // Android restored them in a new process: they save as the open profile, until a session runs.
            val (restoredCreate, restoredEdit) = openForms()
            restoredCreate.onCreateClick()
            advanceUntilIdle()
            assertEquals(listOf(HttpMethod.Post), writes, "a restored form saves")
            writes.clear()

            management.begin(primary, profileToken = null, scope = null)
            restoredEdit.onSaveClick()
            val (create, edit) = openForms()
            management.end()
            create.onCreateClick()
            edit.onSaveClick()
            advanceUntilIdle()
            assertEquals(emptyList<HttpMethod>(), writes, "saved as the open profile")
            assertNotNull(create.uiState.value.error)
            assertNotNull(edit.uiState.value.error)

            management.begin(primary, profileToken = null, scope = null)
            create.onCreateClick()
            edit.onSaveClick()
            advanceUntilIdle()
            assertEquals(emptyList<HttpMethod>(), writes, "saved in somebody else's session")

            val (newCreate, newEdit) = openForms()
            newCreate.onCreateClick()
            newEdit.onSaveClick()
            advanceUntilIdle()
            assertEquals(2, writes.size, "forms opened in the running session save")
        } finally {
            client.close()
            Dispatchers.resetMain()
        }
    }

    private companion object {
        const val PROFILE =
            """{"id":"42","name":"Reader","created_at":"2026-01-01T00:00:00Z","updated_at":"2026-01-01T00:00:00Z"}"""
    }
}
