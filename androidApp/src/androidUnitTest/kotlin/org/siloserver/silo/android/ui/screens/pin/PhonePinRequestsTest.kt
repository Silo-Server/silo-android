package org.siloserver.silo.android.ui.screens.pin

import kotlinx.coroutines.test.runTest
import org.siloserver.silo.common.pairing.CompanionPairingAccount
import org.siloserver.silo.common.pairing.CompanionPairingServer
import org.siloserver.silo.common.pairing.CompanionPairingTarget
import org.siloserver.silo.common.pairing.CompanionServerIdentitySource
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.DefaultIdentityTransitionBarrier
import org.siloserver.silo.network.api.PinRequestApi
import org.siloserver.silo.network.api.PinRequestCapability
import org.siloserver.silo.network.api.PinRequestPoll
import org.siloserver.silo.network.api.PinRequestStarted
import org.siloserver.silo.network.api.PinRequestSummary
import org.siloserver.silo.network.api.PinRequestVerdict
import org.siloserver.silo.pairing.PairingEndpoint
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** Answers summaries per "server/account"; anyone else gets the server's 404. */
internal class FakePinSummaryApi : PinRequestApi {
    val asked: MutableList<String?> = Collections.synchronizedList(mutableListOf())
    val answers = mutableMapOf<String, ApiResult<PinRequestSummary>>()

    /** Runs before each answer, so a test can hold one back. */
    var beforeSummary: suspend (id: String) -> Unit = {}

    override suspend fun summary(scope: AuthScopeSnapshot, id: String): ApiResult<PinRequestSummary> {
        asked += "${scope.serverId}/${scope.accountId}"
        beforeSummary(id)
        return answers["${scope.serverId}/${scope.accountId}"] ?: ApiResult.Error(404, "not_found", "")
    }
    override suspend fun verify(scope: AuthScopeSnapshot, id: String, pin: String): ApiResult<PinRequestVerdict> {
        asked += "verify ${scope.serverId}/${scope.accountId} $id"
        return ApiResult.Success(PinRequestVerdict(true, "approved"))
    }
    override suspend fun capability(serverUrl: String): ApiResult<PinRequestCapability> = error("unused")
    override suspend fun start(scope: AuthScopeSnapshot, profileId: String, deviceName: String, devicePlatform: String): ApiResult<PinRequestStarted> = error("unused")
    override suspend fun poll(scope: AuthScopeSnapshot, id: String): ApiResult<PinRequestPoll> = error("unused")
    override suspend fun cancel(scope: AuthScopeSnapshot, id: String): ApiResult<Unit> = error("unused")
    override suspend fun lookupCodeAt(serverUrl: String, code: String): ApiResult<PinRequestSummary> = error("unused")
    override suspend fun verifyCodeAt(serverUrl: String, code: String, pin: String): ApiResult<PinRequestVerdict> = error("unused")
}

class PhonePinRequestsTest {
    private val request = "0b0f6a52-6f0e-4d0c-9d53-2f6f3c1d7a10"
    private val api = FakePinSummaryApi()
    private val asked get() = api.asked
    private val answers get() = api.answers

    private val servers = listOf(
        CompanionPairingServer(
            "home", "https://home.example", "Home", isActive = true,
            accounts = listOf(
                CompanionPairingAccount("alex", "alex", isCurrent = true),
                CompanionPairingAccount("sam", "sam"),
                CompanionPairingAccount("old", "old", needsSignIn = true),
            ),
        ),
        CompanionPairingServer("other", "https://other.example", "Other", accounts = listOf(CompanionPairingAccount("kim", "kim"))),
    )

    /** Servers that can't be asked who they are right now. */
    private val silent = mutableSetOf<String>()

    private val requests = PhonePinRequests(
        api = api,
        identitySource = object : CompanionServerIdentitySource {
            override suspend fun identity(server: CompanionPairingServer) = "S-${server.id}".takeIf { server.id !in silent }
            override suspend fun endpoints(server: CompanionPairingServer): List<PairingEndpoint>? = null
        },
        identityTransitions = DefaultIdentityTransitionBarrier(),
        savedServerUrl = { null },
    )

    private fun tv(server: String = "S-home") =
        CompanionPairingTarget("tv", "Fake name", "192.168.1.9", 1, state = "pin", serverIdentity = server, requestId = request)

    @Test
    fun theAccountThatAskedAnswersEvenWhenAnotherIsInUse() = runTest {
        answers["home/sam"] = ApiResult.Success(PinRequestSummary("pending", "Alice", "Living Room"))
        val offer = assertIs<PhonePinCheck.Offer>(requests.check(tv(), servers)).offer
        assertEquals("Living Room", offer.summary.deviceName)
        assertEquals(setOf<String?>("home/alex", "home/sam"), asked.toSet())
        offer.request.verify("1234")
        assertEquals("verify home/sam $request", asked.last())
    }

    @Test
    fun anotherAccountAnswersWhenTheOneInUseMustSignInAgain() = runTest {
        answers["home/sam"] = ApiResult.Success(PinRequestSummary("pending", "Alice", "Living Room"))
        answers["home/alex"] = ApiResult.Error(401, "unauthorized", "")
        assertIs<PhonePinCheck.Offer>(requests.check(tv(), servers))
        asked.clear()
        val expired = servers.map { server -> server.copy(accounts = server.accounts.map { it.copy(needsSignIn = it.needsSignIn || it.isCurrent) }) }
        assertIs<PhonePinCheck.Offer>(requests.check(tv(), expired))
        assertEquals(listOf<String?>("home/sam"), asked.toList())
    }

    @Test
    fun othersSeeNothingAndOtherServersAreNotAsked() = runTest {
        assertIs<PhonePinCheck.Refused>(requests.check(tv(), servers))
        asked.clear()
        assertIs<PhonePinCheck.Refused>(requests.check(tv("S-unsaved"), servers))
        assertIs<PhonePinCheck.Refused>(requests.check(tv().copy(state = "login"), servers))
        assertEquals(emptyList<String?>(), asked.toList())
    }

    @Test
    fun aRequestThatIsOverIsRefusedAndASilentServerIsAskedAgain() = runTest {
        answers["home/alex"] = ApiResult.Success(PinRequestSummary("approved", "Alice", "TV"))
        assertIs<PhonePinCheck.Refused>(requests.check(tv(), servers))
        answers["home/alex"] = ApiResult.NetworkError(RuntimeException("offline"))
        assertIs<PhonePinCheck.Unknown>(requests.check(tv(), servers))
    }

    @Test
    fun aServerThatCouldNotBeIdentifiedIsAskedAgain() = runTest {
        silent += "home"
        assertIs<PhonePinCheck.Unknown>(requests.check(tv(), servers))
        assertEquals(emptyList<String?>(), asked.toList())
    }

    @Test
    fun aSessionThatCouldNotBeRenewedIsAskedAgain() = runTest {
        answers["home/sam"] = ApiResult.Error(401, "unauthorized", "")
        assertIs<PhonePinCheck.Unknown>(requests.check(tv(), servers))
        answers["home/sam"] = ApiResult.Success(PinRequestSummary("pending", "Alice", "Living Room"))
        assertIs<PhonePinCheck.Offer>(requests.check(tv(), servers))
    }
}
