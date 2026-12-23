package org.siloserver.silo.tv.ui.screens.profiles

import org.siloserver.silo.network.apiv2.ApiV2Gate

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.siloserver.silo.model.profile.Profile
import org.siloserver.silo.network.DefaultIdentityTransitionBarrier
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.api.ProfileApi
import org.siloserver.silo.repository.ProfileRepository
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

@OptIn(ExperimentalCoroutinesApi::class)
class TvProfileSelectionManageGateTest {

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `refresh updates the pending delete and drops a promoted or missing profile`() = runTest {
        val primary = Profile(id = "p1", name = "Alice", isPrimary = true)
        val child = Profile(id = "p2", name = "Kid")
        val profiles = mutableListOf(primary, child)
        val picker = TvProfileSelectionViewModel(createProfileRepository(profiles), consumeSkipsSingleProfile = { false })
        picker.uiState.first { !it.isLoading }
        picker.toggleManageMode()
        picker.requestDelete(child)
        assertEquals(child.name, picker.uiState.value.deleteCandidate?.name)

        profiles[1] = child.copy(name = "Sam")
        picker.loadProfiles()
        assertEquals("Sam", picker.uiState.first { !it.isLoading }.deleteCandidate?.name)

        profiles[0] = primary.copy(isPrimary = false)
        profiles[1] = child.copy(isPrimary = true)
        picker.loadProfiles()
        assertNull(picker.uiState.first { !it.isLoading }.deleteCandidate)
        picker.requestDelete(child)
        assertNull(picker.uiState.value.deleteCandidate)

        picker.requestDelete(profiles.first())
        assertEquals(primary.id, picker.uiState.value.deleteCandidate?.id)
        profiles.removeAt(0)
        picker.loadProfiles()
        assertNull(picker.uiState.first { !it.isLoading }.deleteCandidate)
    }

    private fun createProfileRepository(profiles: List<Profile>): ProfileRepository {
        fun responseBody() = buildString {
            append("""{"items":[""")
            append(profiles.joinToString(",") { """{"id":"${it.id}","name":"${it.name}","is_primary":${it.isPrimary},"created_at":"2026-01-01T00:00:00Z","updated_at":"2026-01-01T00:00:00Z"}""" })
            append("""]}""")
        }
        val engine = MockEngine {
            respond(
                content = responseBody(),
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }
        val client = HttpClient(engine) {
            install(ContentNegotiation) { json(SiloJson) }
        }
        val tokenManager = TokenManagerImpl(DefaultIdentityTransitionBarrier())
        return ProfileRepository(
            profileApi = ProfileApi(client, ApiV2Gate.Unrestricted),
            tokenManager = tokenManager,
        )
    }
}
