package org.siloserver.silo.common.pairing

import kotlin.test.assertIsNot
import android.app.Application
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.model.auth.DeviceLoginDecisionResponse
import org.siloserver.silo.model.auth.DeviceLoginLookupResponse
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.pairing.PairingEndpoint
import org.siloserver.silo.pairing.PairingMessage
import org.siloserver.silo.pairing.PairingReceiverState
import org.siloserver.silo.pairing.PairingServerStatus
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

private class ScriptedPhoneTransport : PairingTransport {
    private val inbound = Channel<PairingMessage>(Channel.UNLIMITED)
    val sent = mutableListOf<PairingMessage>()
    private var nextCode = 1

    override val incoming: Flow<PairingMessage> = inbound.consumeAsFlow()

    init {
        inbound.trySend(
            PairingMessage.Hello(
                tvName = "Living Room",
                tvDeviceId = "tv-1",
                state = PairingReceiverState.Setup,
                supportedVersions = listOf(1),
            ),
        )
    }

    override suspend fun send(message: PairingMessage) {
        sent += message
        if (message is PairingMessage.PushServer) {
            val code = "ABCD-${nextCode.toString().padStart(4, '0')}"
            val matchCode = "MATCH-$nextCode"
            nextCode += 1
            inbound.send(
                PairingMessage.DeviceStarted(
                    serverURL = message.serverURL,
                    userCode = code,
                    matchCode = matchCode,
                ),
            )
        }
    }

    suspend fun signIn(serverURL: String) {
        inbound.send(
            PairingMessage.ServerResult(
                serverURL = serverURL,
                status = PairingServerStatus.SignedIn,
                error = null,
            ),
        )
    }

    override fun close() {
        inbound.close()
    }
}

private class FakeCompanionApprover(
    private val onApprove: suspend (String) -> Unit = {},
) : CompanionDeviceLoginApprover {
    override suspend fun accountName(destination: CompanionPairingDestination): String? =
        destination.account.username ?: "alice"

    val approvals = mutableListOf<String>()
    val denials = mutableListOf<String>()

    override suspend fun lookup(
        destination: CompanionPairingDestination,
        code: String,
    ): ApiResult<DeviceLoginLookupResponse> = ApiResult.Success(
        DeviceLoginLookupResponse(
            status = "pending",
            userCode = code,
            matchCode = if (code == "ABCD-0001") "MATCH-1" else null,
            deviceName = "Living Room",
            devicePlatform = "Android TV",
        ),
    )

    override suspend fun approve(
        destination: CompanionPairingDestination,
        code: String,
        nearby: Boolean,
        abandoned: suspend () -> Unit,
    ): ApiResult<DeviceLoginDecisionResponse> {
        approvals += code
        onApprove(code)
        return ApiResult.Success(DeviceLoginDecisionResponse(status = "approved"))
    }

    override suspend fun deny(
        destination: CompanionPairingDestination,
        code: String,
    ): ApiResult<DeviceLoginDecisionResponse> {
        denials += code
        return ApiResult.Success(DeviceLoginDecisionResponse(status = "denied"))
    }
}

/** The chooser answer that sends every row. */
private val everyAccount: suspend (CompanionAccountChoice) -> Set<String> = { choice -> choice.destinations.map { it.key }.toSet() }

private class FakeCompanionServerStore(
    private val snapshot: CompanionPairingServerSnapshot,
) : CompanionPairingServerStore {
    override suspend fun snapshot(): CompanionPairingServerSnapshot = snapshot
}

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class CompanionPairingCoordinatorTest {
    @Test
    fun onlyUserSelectedServersAreSentToTv() = runTest {
        val transport = ScriptedPhoneTransport()
        val selected = CompanionPairingServer(
            id = "srv-selected",
            url = "https://selected.example",
            displayName = "Selected",
        )
        val skipped = CompanionPairingServer(
            id = "srv-skipped",
            url = "https://skipped.example",
            displayName = "Skipped",
        )
        val coordinator = CompanionPairingCoordinator(
            serverStore = FakeCompanionServerStore(
                CompanionPairingServerSnapshot(
                    activeServerId = skipped.id,
                    servers = listOf(selected, skipped),
                ),
            ),
            deviceLoginApprover = FakeCompanionApprover(
                onApprove = { transport.signIn(selected.url) },
            ),
            transportFactory = { transport },
        )

        val result = coordinator.pair(
            target = CompanionPairingTarget("tv-1", "Living Room", "127.0.0.1", 9999),
            chooseAccounts = { choice -> choice.destinations.filter { it.server.id == selected.id }.map { it.key }.toSet() },
        )

        assertEquals(CompanionPairingResult.Completed(serverCount = 1), result)
        assertEquals(
            listOf(selected.url),
            transport.sent.filterIsInstance<PairingMessage.PushServer>().map { it.serverURL },
        )
        assertEquals(
            CompanionPairingStatus.Completed("Living Room", listOf(CompanionTargetOutcome("Selected", "alice"))),
            coordinator.status.value,
        )
    }

    @Test
    fun signedOutTvGetsOnlyItsServerWithIdentityAndNoChooser() = runTest {
        val transport = ScriptedPhoneTransport()
        val home = CompanionPairingServer(id = "srv-1", url = "https://lib.example", displayName = "Home", isActive = true)
        val other = CompanionPairingServer(id = "srv-2", url = "https://other.example", displayName = "Other")
        val identities = mapOf("srv-1" to "S-HOME", "srv-2" to "S-OTHER")
        val endpoints = listOf(PairingEndpoint.of("https://lib.example", PairingEndpoint.Kind.Public))
        val coordinator = CompanionPairingCoordinator(
            serverStore = FakeCompanionServerStore(CompanionPairingServerSnapshot("srv-1", listOf(home, other))),
            deviceLoginApprover = FakeCompanionApprover(
                onApprove = { transport.signIn("https://other.example") },
            ),
            transportFactory = { transport },
            identitySource = object : CompanionServerIdentitySource {
                override suspend fun identity(server: CompanionPairingServer) = identities[server.id]
                override suspend fun endpoints(server: CompanionPairingServer) = endpoints
            },
        )
        val target = CompanionPairingTarget(
            deviceId = "tv-1", name = "Den TV", host = "127.0.0.1", port = 9999,
            state = "login", serverIdentity = "S-OTHER",
        )
        assertEquals(other, coordinator.serverForSignedOutTv(target))

        var chooserShown = false
        val result = coordinator.pair(target, chooseAccounts = { chooserShown = true; it.initialSelection() })

        assertEquals(CompanionPairingResult.Completed(serverCount = 1), result)
        assertEquals(false, chooserShown)
        val push = transport.sent.filterIsInstance<PairingMessage.PushServer>().single()
        assertEquals("https://other.example", push.serverURL)
        assertEquals("S-OTHER", push.serverIdentity)
        assertEquals(endpoints, push.endpoints)
    }

    @Test
    fun silentTvTimesOutIntoAFailureNotAStuckCard() = runTest {
        val coordinator = arrayOfNulls<CompanionPairingCoordinator>(1)
        val result = pairWithTvThat(onCoordinator = { coordinator[0] = it }) { _, _ -> }
        assertEquals(EnglishResult.Failed("Den TV stopped responding. Try again."), result.inEnglish())
        assertIs<CompanionPairingStatus.Failed>(coordinator[0]?.status?.value)
    }

    /**
     * The TV ends the attempt while the phone shows the code to compare: it
     * cancels, hangs up, or reports the code expired with the connection
     * still open. A signed-out TV keeps its sign-in request, so the card
     * stops waiting for an answer at once and nothing reaches the server.
     */
    @Test
    fun tvEndingTheAttemptDuringTheCodeComparisonApprovesAndDeniesNothing() = runTest {
        val tvEnds = mapOf<String, suspend (Channel<PairingMessage>, String) -> Unit>(
            "Den TV cancelled." to { inbox, _ -> inbox.send(PairingMessage.Cancel(reason = "user_cancelled")); inbox.close() },
            "Den TV closed the connection. Try again." to { inbox, _ -> inbox.close() },
            "The code on Den TV expired. Try again." to { inbox, url ->
                inbox.send(PairingMessage.ServerResult(url, PairingServerStatus.Failed, "expired"))
            },
        )
        for ((message, end) in tvEnds) {
            for (answer in listOf(true, false)) {
                val approver = FakeCompanionApprover()
                var inbox: Channel<PairingMessage>? = null
                var answered = false
                val result = pairWithTvThat(
                    approver = approver,
                    confirm = {
                        end(inbox!!, "https://lib.example")
                        delay(1_000)
                        answered = true
                        answer
                    },
                ) { inbound, push ->
                    inbox = inbound
                    inbound.send(PairingMessage.DeviceStarted(push.serverURL, "ABCD-0001", "MATCH-1"))
                }
                assertEquals(EnglishResult.Failed(message), result.inEnglish(), "answer=$answer")
                assertTrue(!answered, "$message: the card kept waiting for an answer")
                assertTrue(approver.approvals.isEmpty(), "$message answer=$answer")
                assertTrue(approver.denials.isEmpty(), "$message answer=$answer")
            }
        }
    }

    /** Pairs with a TV whose reaction to the pushed server is [onPush]. */
    private suspend fun pairWithTvThat(
        onCoordinator: (CompanionPairingCoordinator) -> Unit = {},
        approver: CompanionDeviceLoginApprover = FakeCompanionApprover(),
        confirm: suspend (CompanionPairingApproval) -> Boolean = { true },
        onPush: suspend (Channel<PairingMessage>, PairingMessage.PushServer) -> Unit,
    ): CompanionPairingResult {
        val transport = object : PairingTransport {
            private val inbound = Channel<PairingMessage>(Channel.UNLIMITED)
            override val incoming: Flow<PairingMessage> = inbound.consumeAsFlow()
            init {
                inbound.trySend(PairingMessage.Hello("Den TV", "tv-1", PairingReceiverState.Setup, listOf(1)))
            }
            override suspend fun send(message: PairingMessage) {
                if (message is PairingMessage.PushServer) onPush(inbound, message)
            }
            override fun close() { inbound.close() }
        }
        val coordinator = CompanionPairingCoordinator(
            serverStore = FakeCompanionServerStore(CompanionPairingServerSnapshot("srv-1", listOf(CompanionPairingServer("srv-1", "https://lib.example", "Home")))),
            deviceLoginApprover = approver,
            transportFactory = { transport },
        )
        onCoordinator(coordinator)
        return coordinator.pair(
            CompanionPairingTarget("tv-1", "Den TV", "127.0.0.1", 9999),
            chooseAccounts = everyAccount,
            confirmMatch = confirm,
        )
    }

    @Test
    fun aClosedCodeStepIsNoFailure() = runTest {
        val approver = object : CompanionDeviceLoginApprover by FakeCompanionApprover() {
            override suspend fun approve(destination: CompanionPairingDestination, code: String, nearby: Boolean, abandoned: suspend () -> Unit) =
                ApiResult.Error(0, "second_factor_canceled", "")
        }
        val coordinator = arrayOfNulls<CompanionPairingCoordinator>(1)
        val result = pairWithTvThat(onCoordinator = { coordinator[0] = it }, approver = approver) { inbound, push ->
            inbound.send(PairingMessage.DeviceStarted(push.serverURL, "ABCD-0001", "MATCH-1"))
        }
        // The person's choice: the card shows a note, not a failed setup.
        assertIsNot<CompanionPairingResult.Failed>(result)
        assertIsNot<CompanionPairingResult.Completed>(result)
        assertIsNot<CompanionPairingStatus.Failed>(coordinator[0]?.status?.value)
    }

    /** What [answer] to the capability read makes of the approval; null when nothing was approved. */
    private suspend fun approvedNearby(answer: suspend () -> Boolean): Boolean? {
        var sent: Boolean? = null
        val approver = object : CompanionDeviceLoginApprover by FakeCompanionApprover() {
            override suspend fun knowsNearbyApproval(server: CompanionPairingServer) = answer()
            override suspend fun approve(destination: CompanionPairingDestination, code: String, nearby: Boolean, abandoned: suspend () -> Unit) =
                ApiResult.Error(409, "conflict", "").also { sent = nearby }
        }
        pairWithTvThat(approver = approver) { inbound, push ->
            inbound.send(PairingMessage.DeviceStarted(push.serverURL, "ABCD-0001", "MATCH-1"))
        }
        return sent
    }

    @Test
    fun onlyAServerThatKnowsNearbyApprovalIsToldOfIt() = runTest {
        assertEquals(true, approvedNearby { true })
        assertEquals(false, approvedNearby { false })
        assertEquals(true, approvedNearby { delay(500); true }, "a read that is almost done")
    }

    @Test
    fun aServerThatDoesNotAnswerHoldsTheApprovalForASecondAtMost() = runTest {
        assertEquals(false, approvedNearby { awaitCancellation() })
        assertTrue(testScheduler.currentTime <= 1_000L, "took ${testScheduler.currentTime} ms")
    }

    @Test
    fun aTvThatLeavesDuringThatSecondIsNotApproved() = runTest {
        var inbox: Channel<PairingMessage>? = null
        var approved = false
        val approver = object : CompanionDeviceLoginApprover by FakeCompanionApprover() {
            override suspend fun knowsNearbyApproval(server: CompanionPairingServer): Boolean {
                delay(500)
                inbox!!.send(PairingMessage.Cancel(reason = "user_cancelled"))
                awaitCancellation()
            }
            override suspend fun approve(destination: CompanionPairingDestination, code: String, nearby: Boolean, abandoned: suspend () -> Unit) =
                ApiResult.Success(DeviceLoginDecisionResponse("approved")).also { approved = true }
        }
        val result = pairWithTvThat(approver = approver) { inbound, push ->
            inbox = inbound
            inbound.send(PairingMessage.DeviceStarted(push.serverURL, "ABCD-0001", "MATCH-1"))
        }
        assertEquals(EnglishResult.Failed("Den TV cancelled."), result.inEnglish())
        assertEquals(false, approved)
    }

    /** A Roku keeps one server and refuses a second push (silo-roku `docs/companion-pairing.md` section 4). */
    @Test
    fun aRokuIsSentOneServerEvenIfMoreAreChosen() = runTest {
        val transport = ScriptedPhoneTransport()
        val home = CompanionPairingServer(id = "srv-home", url = "https://home.example", displayName = "Home")
        val cabin = CompanionPairingServer(id = "srv-cabin", url = "https://cabin.example", displayName = "Cabin")
        val coordinator = CompanionPairingCoordinator(
            serverStore = FakeCompanionServerStore(
                CompanionPairingServerSnapshot(activeServerId = home.id, servers = listOf(home, cabin)),
            ),
            deviceLoginApprover = FakeCompanionApprover(onApprove = { transport.signIn(home.url) }),
            transportFactory = { transport },
        )

        val result = coordinator.pair(
            target = CompanionPairingTarget("roku-1", "Den Roku", "127.0.0.1", 52827, isRoku = true),
            chooseAccounts = everyAccount,
        )

        assertEquals(CompanionPairingResult.Completed(serverCount = 1), result)
        assertEquals(listOf(home.url), transport.sent.filterIsInstance<PairingMessage.PushServer>().map { it.serverURL })
    }
}

/** [CompanionPairingResult] with its text in English, as the phone's card reads it (shared by the pairing tests). */
internal sealed interface EnglishResult {
    data class Completed(val serverCount: Int, val failures: List<EnglishOutcome> = emptyList()) : EnglishResult
    data class Failed(val message: String) : EnglishResult
}

/** [CompanionTargetOutcome] with its failure in English. */
internal data class EnglishOutcome(val serverName: String, val accountName: String?, val failure: String? = null)

internal fun CompanionPairingText.inEnglish(): String =
    resolve(ApplicationProvider.getApplicationContext<Application>().resources, rtl = false)

internal fun CompanionPairingResult.inEnglish(): EnglishResult = when (this) {
    is CompanionPairingResult.Completed ->
        EnglishResult.Completed(serverCount, failures.map { it.inEnglish() })
    is CompanionPairingResult.Failed -> EnglishResult.Failed(text.inEnglish())
    else -> error("No text to read: $this")
}

internal fun CompanionTargetOutcome.inEnglish() = EnglishOutcome(serverName, accountName, failure?.inEnglish())
