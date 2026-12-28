package org.siloserver.silo.tv.ui.screens.profiles

import androidx.lifecycle.viewModelScope
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.siloserver.silo.model.profile.Profile
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.DefaultIdentityTransitionBarrier
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.api.PinRequestPoll
import org.siloserver.silo.network.api.ProfileApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.repository.ProfileRepository
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** What the picker does with a phone's answer. Runs on virtual time through the main dispatcher. */
@OptIn(ExperimentalCoroutinesApi::class)
class TvProfileSelectionPhonePinTest {
    private val main = UnconfinedTestDispatcher()
    private val api = FakePinRequestApi()
    private val barrier = DefaultIdentityTransitionBarrier()

    /** What the picker committed, and a live scope for the repository to check the answer's against. */
    private val opened = mutableListOf<Pair<String?, String?>>()
    private val tokens = object : TokenManager by TokenManagerImpl(barrier) {
        override suspend fun snapshotCurrentScope() =
            AuthScopeSnapshot("server", null, "https://home.example", null, identityGeneration = barrier.generation.value)

        override suspend fun getCurrentServerId() = "server"

        override suspend fun setProfileIdentity(profileId: String?, profileToken: String?) {
            opened += profileId to profileToken
        }
    }
    private var shown: TvProfileSelectionViewModel? = null
    private val typedAnswer = CompletableDeferred<String>()
    private val locked = Profile(id = "p1", name = "Alice", isPrimary = true, hasPin = true)
    private val other = Profile(id = "p2", name = "Kid", hasPin = true)

    @BeforeTest
    fun setUp() = Dispatchers.setMain(main)

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    private suspend fun picker(): TvProfileSelectionViewModel {
        val list = listOf(locked, other).joinToString(",") {
            """{"id":"${it.id}","name":"${it.name}","is_primary":${it.isPrimary},"has_pin":true,"created_at":"2026-01-01T00:00:00Z","updated_at":"2026-01-01T00:00:00Z"}"""
        }
        val client = HttpClient(MockEngine) {
            engine {
                // Its own threads would run the picker's coroutines beside the test's.
                dispatcher = main
                addHandler { request ->
                    val content = if (request.url.encodedPath.endsWith("/verify-pin")) typedAnswer.await() else """{"items":[$list]}"""
                    respond(content, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                }
            }
            install(ContentNegotiation) { json(SiloJson) }
        }
        val phone = TvPhonePin(
            api = api,
            captureScope = { tokens.snapshotCurrentScope() },
            identityOf = { null },
            announce = { null },
            stopAnnouncing = {},
            deviceName = { "TV" },
            cleanup = CoroutineScope(main),
            nowMillis = { main.scheduler.currentTime },
        )
        val repository = ProfileRepository(
            profileApi = ProfileApi(client, ApiV2Gate.Unrestricted),
            tokenManager = tokens,
            identityTransitions = barrier,
        )
        return TvProfileSelectionViewModel(repository, consumeSkipsSingleProfile = { false }, phonePin = phone).also { picker ->
            shown = picker
            picker.uiState.first { !it.isLoading }
            picker.onScreenStarted()
        }
    }

    /** The body is not on the main dispatcher, so each call into the picker runs through before the next line. */
    private fun onVirtualTime(body: suspend TestScope.() -> Unit) = runTest(StandardTestDispatcher(main.scheduler)) {
        try {
            body()
        } finally {
            // An open prompt polls for ever, and a failed test would wait for it.
            shown?.viewModelScope?.cancel()
        }
    }

    private fun approve() {
        api.pollAnswer = { ApiResult.Success(PinRequestPoll("approved", 2, "proof")) }
    }

    @Test
    fun `a phone's answer opens the profile, and a typed answer still in flight changes nothing`() = onVirtualTime {
        val picker = picker()
        picker.onProfileSelected(locked)
        assertNotNull(picker.phonePinLink.value)
        picker.onPinEntered("0000")
        approve()
        testScheduler.advanceTimeBy(2_001)
        assertNull(picker.uiState.value.pinProfile)
        assertNull(picker.phonePinLink.value)
        assertEquals(listOf("r1"), api.cancelled)
        assertEquals(locked.id, picker.uiState.value.selectedProfileId)
        assertEquals(listOf<Pair<String?, String?>>(locked.id to "proof"), opened)

        typedAnswer.complete("""{"valid":false}""")
        testScheduler.advanceTimeBy(1_000)
        assertNull(picker.uiState.value.pinError)
        assertFalse(picker.uiState.value.isVerifyingPin)
        assertEquals(locked.id, picker.uiState.value.selectedProfileId)
        assertEquals(1, opened.size)
    }

    @Test
    fun `every way out of the prompt takes the code down and cancels it`() = onVirtualTime {
        val picker = picker()
        picker.onProfileSelected(locked)
        picker.onPinDialogDismissed()
        assertNull(picker.phonePinLink.value)
        assertEquals(listOf("r1"), api.cancelled)

        picker.onProfileSelected(locked)
        picker.onScreenStopped()
        assertNull(picker.phonePinLink.value)
        assertEquals(listOf("r1", "r2"), api.cancelled)
        picker.onScreenStarted()
        assertNotNull(picker.phonePinLink.value)

        picker.onProfileSelected(other)
        assertEquals(listOf("r1", "r2", "r3"), api.cancelled)
        approve()
        picker.onPinDialogDismissed()
        testScheduler.advanceTimeBy(10_000)
        assertNull(picker.uiState.value.selectedProfileId)
    }

    @Test
    fun `the prompt before manage mode opens no profile and shows no code`() = onVirtualTime {
        val picker = picker()
        picker.toggleManageMode()
        assertEquals(locked.id, picker.uiState.value.pinProfile?.id)
        testScheduler.advanceTimeBy(5_000)
        assertEquals(0, api.starts)
        assertNull(picker.phonePinLink.value)
    }
}
