package org.siloserver.silo.tv.ui.screens.auth

import kotlinx.coroutines.test.runTest
import org.siloserver.silo.model.auth.SetupStatusResponse
import org.siloserver.silo.model.auth.SignupStatusResponse
import org.siloserver.silo.model.server.ServerContract
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.apiv2.ApiV2ProbeResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class TvServerSetupUrlProbeTest {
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
}
