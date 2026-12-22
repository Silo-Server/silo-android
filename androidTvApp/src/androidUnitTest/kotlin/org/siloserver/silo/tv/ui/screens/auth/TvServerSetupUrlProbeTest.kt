package org.siloserver.silo.tv.ui.screens.auth

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.model.auth.SetupStatusResponse
import org.siloserver.silo.model.auth.SignupStatusResponse
import org.siloserver.silo.model.server.ServerContract
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.apiv2.ApiV2ProbeResult
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import org.siloserver.silo.common.i18n.text

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class TvServerSetupUrlProbeTest {
    private val resources = ApplicationProvider.getApplicationContext<Application>().resources

    /** Setup text as the screen shows it in English. */
    private fun UiText.inEnglish(): String = text(resources)

    @Test
    fun probeCandidatesContinueToHttpFallbackAfterHttpsHttpError() = runTest {
        val setupRequests = mutableListOf<String>()
        val signupRequests = mutableListOf<String>()

        val result = probeTvServerSetupCandidates(
            candidates = listOf("https://media.local", "http://media.local"),
            getSetupStatus = { candidate ->
                setupRequests += candidate
                if (candidate.startsWith("https://")) {
                    ApiResult.Error(502, "bad_gateway", "TLS endpoint failed")
                } else {
                    ApiResult.Success(SetupStatusResponse(needsSetup = false))
                }
            },
            getSignupStatus = { candidate ->
                signupRequests += candidate
                ApiResult.Success(SignupStatusResponse(enabled = true))
            },
        )

        val success = assertIs<TvServerSetupProbeResult.Success>(result)
        assertEquals("http://media.local", success.serverUrl)
        assertEquals(TvServerSetupDestination.Login(signupEnabled = true), success.destination)
        assertEquals(listOf("https://media.local", "http://media.local"), setupRequests)
        assertEquals(listOf("http://media.local"), signupRequests)
    }

    @Test
    fun bareHttpErrorOnLastCandidateUsesTheGenericUnreachableMessage() = runTest {
        val result = probeTvServerSetupCandidates(
            candidates = listOf("https://media.local"),
            getSetupStatus = { ApiResult.Error(404, "", "") },
            getSignupStatus = { ApiResult.Success(SignupStatusResponse(enabled = false)) },
        )

        val failure = assertIs<TvServerSetupProbeResult.Failure>(result)
        assertEquals("Could not reach a Silo server at that address.", failure.message.inEnglish())
    }

    @Test
    fun httpErrorWithServerMessageKeepsThatMessage() = runTest {
        val result = probeTvServerSetupCandidates(
            candidates = listOf("https://media.local"),
            getSetupStatus = { ApiResult.Error(503, "unavailable", "Server is starting") },
            getSignupStatus = { ApiResult.Success(SignupStatusResponse(enabled = false)) },
        )

        val failure = assertIs<TvServerSetupProbeResult.Failure>(result)
        assertEquals("Could not reach server: Server is starting", failure.message.inEnglish())
    }

    @Test
    fun failedProbeWithSuccessfulSetupYieldsV2NotUnknown() = runTest {
        // A transient probe failure (or timeout) is no verdict; the v2 setup
        // call succeeding is proof of v2, so the connect result carries V2
        // for setServerUrl to record over any stale UPDATE_REQUIRED.
        val result = probeTvServerSetupCandidates(
            candidates = listOf("https://media.local"),
            getSetupStatus = { ApiResult.Success(SetupStatusResponse(needsSetup = false)) },
            getSignupStatus = { ApiResult.Success(SignupStatusResponse(enabled = false)) },
            probeContract = { ApiV2ProbeResult.Failure(ApiV2ProbeResult.Kind.TIMEOUT) },
        )

        val success = assertIs<TvServerSetupProbeResult.Success>(result)
        assertEquals(ServerContract.V2, success.contract)
    }

    @Test
    fun updateServerProbeStillShortCircuitsBeforeSetup() = runTest {
        var setupCalls = 0
        val result = probeTvServerSetupCandidates(
            candidates = listOf("https://media.local"),
            getSetupStatus = { setupCalls += 1; ApiResult.Success(SetupStatusResponse(needsSetup = false)) },
            getSignupStatus = { ApiResult.Success(SignupStatusResponse(enabled = false)) },
            probeContract = { ApiV2ProbeResult.UpdateServer },
        )

        val failure = assertIs<TvServerSetupProbeResult.Failure>(result)
        assertEquals(ServerContract.UPDATE_REQUIRED_MESSAGE, failure.message.inEnglish())
        assertEquals(0, setupCalls)
    }

    @Test
    fun jellyfinCompatProbeShortCircuitsWithDedicatedError() = runTest {
        var setupCalls = 0
        val result = probeTvServerSetupCandidates(
            candidates = listOf("https://jellyfin.media.local", "http://jellyfin.media.local"),
            getSetupStatus = { setupCalls += 1; ApiResult.Success(SetupStatusResponse(needsSetup = false)) },
            getSignupStatus = { ApiResult.Success(SignupStatusResponse(enabled = false)) },
            probeContract = { ApiV2ProbeResult.JellyfinCompatEndpoint },
        )

        val failure = assertIs<TvServerSetupProbeResult.Failure>(result)
        assertEquals(
            "This address is for Jellyfin-compatible apps. Use your main Silo server address instead.",
            failure.message.inEnglish(),
        )
        assertEquals(0, setupCalls)
    }

    @Test
    fun jellyfinCompatSetupErrorShortCircuitsWithDedicatedError() = runTest {
        val result = probeTvServerSetupCandidates(
            candidates = listOf("https://jellyfin.media.local", "http://jellyfin.media.local"),
            getSetupStatus = { ApiResult.Error(404, "jellyfin_compat_endpoint", "server detail") },
            getSignupStatus = { ApiResult.Success(SignupStatusResponse(enabled = false)) },
        )

        val failure = assertIs<TvServerSetupProbeResult.Failure>(result)
        assertEquals(
            "This address is for Jellyfin-compatible apps. Use your main Silo server address instead.",
            failure.message.inEnglish(),
        )
    }
}
