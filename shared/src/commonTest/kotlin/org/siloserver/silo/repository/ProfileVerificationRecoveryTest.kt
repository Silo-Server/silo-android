package org.siloserver.silo.repository

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.network.AccessChangeSignals
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.DefaultIdentityTransitionBarrier
import org.siloserver.silo.network.IdentityTransitionBarrier
import org.siloserver.silo.network.IdentityTransitionKind
import org.siloserver.silo.network.ProfileIdentity
import org.siloserver.silo.network.StaleProfileReport
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.api.ProfileApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * A stale PIN profile token (403 `profile_verification_required`) must send the
 * user back to profile selection without signing them out, and only for the
 * identity that is actually active.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ProfileVerificationRecoveryTest {

    private val serverUrl = "https://silo.example"

    private class ScopedTokenManager(
        private val barrier: IdentityTransitionBarrier,
        private val delegate: TokenManagerImpl = TokenManagerImpl(),
    ) : TokenManager by delegate {
        override suspend fun snapshotCurrentScope() = AuthScopeSnapshot(
            serverId = "server-1",
            profileId = delegate.getProfileId(),
            serverUrl = delegate.getServerUrl(),
            profileToken = delegate.getProfileToken(),
            identityGeneration = barrier.generation.value,
            isIdentityGenerationStamped = true,
            credentialEpoch = 1,
        )

        override suspend fun getCurrentServerId(): String = "server-1"

        // Interface delegation would read the delegate's identity otherwise.
        override suspend fun getProfileIdentity(): ProfileIdentity = delegate.getProfileIdentity()
    }

    private class Fixture(
        val barrier: DefaultIdentityTransitionBarrier,
        val tokens: ScopedTokenManager,
        val profiles: ProfileRepository,
        val recovery: ProfileVerificationRecovery,
    )

    private suspend fun kotlinx.coroutines.test.TestScope.fixture(): Fixture {
        val barrier = DefaultIdentityTransitionBarrier()
        val tokens = ScopedTokenManager(barrier)
        tokens.setServerUrl(serverUrl)
        tokens.saveTokens("access", "refresh", 3_600)
        val noOpClient = HttpClient(MockEngine { _ ->
            respond("{}", HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
        })
        val profiles = ProfileRepository(
            profileApi = ProfileApi(noOpClient, ApiV2Gate.Unrestricted),
            tokenManager = tokens,
            identityTransitions = barrier,
        )
        profiles.selectProfile("kid", "stale-pin-token")
        val recovery = ProfileVerificationRecovery(AccessChangeSignals(), tokens, profiles, barrier, backgroundScope)
        return Fixture(barrier, tokens, profiles, recovery)
    }

    private fun report(pinned: AuthScopeSnapshot? = null) =
        StaleProfileReport("$serverUrl/api/v2/home/sections", "kid", "stale-pin-token", pinned)

    @Test
    fun `a stale profile token clears the profile and keeps the sign-in`() = runTest {
        val f = fixture()

        f.recovery.handle(report())

        assertNull(f.tokens.getProfileId())
        assertNull(f.tokens.getProfileToken())
        assertEquals("access", f.tokens.getAccessToken(), "the account must stay signed in")
        assertEquals("refresh", f.tokens.getRefreshToken())
        val prompt = assertNotNull(f.recovery.pending.value)
        assertEquals(
            ProfilePromptAction.Navigate,
            f.recovery.actionFor(prompt, "home", deferRoutes = setOf("player")),
        )
    }

    @Test
    fun `a refusal for a token that was already replaced is ignored`() = runTest {
        val f = fixture()
        // The user re-entered the PIN before the late response arrived.
        f.profiles.selectProfile("kid", "fresh-pin-token")

        f.recovery.handle(report())

        assertEquals("kid", f.tokens.getProfileId())
        assertEquals("fresh-pin-token", f.tokens.getProfileToken())
        assertNull(f.recovery.pending.value)
    }

    @Test
    fun `a pinned background request from an earlier identity is ignored`() = runTest {
        val f = fixture()
        val captured = f.tokens.snapshotCurrentScope()
        // Same profile id and token, but the identity moved since the capture.
        f.barrier.changing(IdentityTransitionKind.PROFILE_SWITCH) { }

        f.recovery.handle(report(pinned = captured))

        assertEquals("kid", f.tokens.getProfileId())
        assertNull(f.recovery.pending.value)
    }

    @Test
    fun `a failing clear does not stop later reports`() = runTest {
        val barrier = DefaultIdentityTransitionBarrier()
        var failNext = true
        barrier.installGate {
            if (failNext) {
                failNext = false
                error("gate failed")
            }
        }
        val tokens = ScopedTokenManager(barrier)
        tokens.setServerUrl(serverUrl)
        tokens.saveTokens("access", "refresh", 3_600)
        tokens.setProfileIdentity("kid", "stale-pin-token")
        val profiles = ProfileRepository(
            profileApi = ProfileApi(HttpClient(MockEngine { respond("{}") }), ApiV2Gate.Unrestricted),
            tokenManager = tokens,
            identityTransitions = barrier,
        )
        val signals = AccessChangeSignals()
        val recovery = ProfileVerificationRecovery(signals, tokens, profiles, barrier, backgroundScope)
        testScheduler.runCurrent()

        signals.reportStaleProfile(report())
        testScheduler.runCurrent()
        assertEquals("kid", tokens.getProfileId(), "the failed attempt changed nothing")

        signals.reportStaleProfile(report())
        testScheduler.runCurrent()
        assertNull(tokens.getProfileId())
        assertNotNull(recovery.pending.value)
    }
}
