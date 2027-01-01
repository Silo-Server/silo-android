package org.siloserver.silo.common.pairing

import android.app.Application
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.DefaultIdentityTransitionBarrier
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.api.DefaultDeviceLoginApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.pairing.PairingMessage
import org.siloserver.silo.pairing.PairingReceiverState
import org.siloserver.silo.pairing.PairingServerStatus
import org.siloserver.silo.repository.DeviceLoginRepository
import org.siloserver.silo.repository.RecentSecondFactor
import kotlin.test.Test
import kotlin.test.assertEquals

/** The approvals the phone's card sends when one of a server's nodes doesn't know `nearby` yet. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class CompanionNearbyApprovalTest {
    private val url = "https://lib.example"
    private val inbound = Channel<PairingMessage>(Channel.UNLIMITED)
    private val approvals = mutableListOf<String>()
    private val prompts = RecentSecondFactor(verify = { _, _ -> ApiResult.Success(Unit) }, currentScope = { null }, nowMillis = { 0 })

    private val memberNotKnown = HttpStatusCode.UnprocessableEntity to
        """{"type":"https://siloserver.org/docs/api/v2/problems/validation_failed","title":"Refused","status":422,"instance":"urn:test","errors":[{"location":"body.nearby","code":"unknown_field"}]}"""
    private val codeWanted = HttpStatusCode.Forbidden to
        """{"type":"https://siloserver.org/docs/api/v2/problems/recent_second_factor_required","title":"Refused","status":403,"instance":"urn:test","second_factor":{"methods":["totp"]}}"""

    private val tv = object : PairingTransport {
        override val incoming: Flow<PairingMessage> = inbound.consumeAsFlow()
        override suspend fun send(message: PairingMessage) {
            if (message is PairingMessage.PushServer) inbound.send(PairingMessage.DeviceStarted(url, "ABCD-0001", "MATCH-1"))
        }
        override fun close() { inbound.close() }
    }

    /** Pairs with a server whose approvals are answered by [answer], told how many came before. */
    private suspend fun TestScope.pair(
        alongside: suspend CoroutineScope.() -> Unit = {},
        answer: suspend (earlier: Int) -> Pair<HttpStatusCode, String>,
    ): EnglishResult {
        inbound.send(PairingMessage.Hello("Den TV", "tv-1", PairingReceiverState.Setup, listOf(1)))
        val client = HttpClient(MockEngine) {
            engine {
                dispatcher = StandardTestDispatcher(testScheduler)
                addHandler { request ->
                    val (status, body) = when (request.url.encodedPath.substringAfter("/auth/")) {
                        "device/capability" -> HttpStatusCode.OK to
                            """{"revision":"1","state":"available","remote_playback_handoff":true,"protocol_versions":[2],"nearby_approval":true}"""
                        "device" -> HttpStatusCode.OK to """{"status":"pending","user_code":"ABCD-0001","match_code":"MATCH-1","device_name":"Den TV","device_platform":"android-tv"}"""
                        "device/approve" -> {
                            approvals += request.body.toByteArray().decodeToString()
                            answer(approvals.size - 1)
                        }
                        else -> HttpStatusCode.NotFound to "{}"
                    }
                    respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))
                }
            }
            install(ContentNegotiation) { json(SiloJson) }
        }
        val coordinator = CompanionPairingCoordinator(
            serverStore = object : CompanionPairingServerStore {
                override suspend fun snapshot() =
                    CompanionPairingServerSnapshot("srv-1", listOf(CompanionPairingServer("srv-1", url, "Home")))
            },
            deviceLoginApprover = RepositoryCompanionDeviceLoginApprover(
                DeviceLoginRepository(DefaultDeviceLoginApi(client, ApiV2Gate.Unrestricted), secondFactor = prompts),
                DefaultIdentityTransitionBarrier(),
            ),
            transportFactory = { tv },
        )
        val helper = launch { alongside() }
        return try {
            coordinator.pair(CompanionPairingTarget("tv-1", "Den TV", "127.0.0.1", 9999)).inEnglish()
        } finally {
            helper.cancel()
        }
    }

    @Test
    fun aTvThatCancelsBeforeTheRefusalIsNotApprovedAgain() = runTest {
        val result = pair { earlier ->
            if (earlier == 0) {
                inbound.send(PairingMessage.Cancel(reason = "user_cancelled"))
                delay(200)
                memberNotKnown
            } else {
                HttpStatusCode.OK to """{"status":"approved"}"""
            }
        }
        assertEquals(listOf("""{"code":"ABCD-0001","nearby":true}"""), approvals)
        assertEquals(EnglishResult.Failed("Den TV cancelled."), result)
    }

    @Test
    fun theMemberStaysOutForTheRestOfTheApproval() = runTest {
        val result = pair(
            alongside = {
                prompts.prompt.filterNotNull().first()
                prompts.onCodeChanged("123456")
                prompts.submit()
            },
        ) { earlier ->
            when (earlier) {
                0 -> memberNotKnown
                1 -> codeWanted
                else -> {
                    inbound.send(PairingMessage.ServerResult(url, PairingServerStatus.SignedIn, null))
                    HttpStatusCode.OK to """{"status":"approved"}"""
                }
            }
        }
        assertEquals(
            listOf("""{"code":"ABCD-0001","nearby":true}""", """{"code":"ABCD-0001"}""", """{"code":"ABCD-0001"}"""),
            approvals,
        )
        assertEquals(EnglishResult.Completed(1), result)
    }
}
