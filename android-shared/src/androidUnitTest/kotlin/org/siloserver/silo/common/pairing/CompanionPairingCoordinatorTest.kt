package org.siloserver.silo.common.pairing

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.model.auth.DeviceLoginDecisionResponse
import org.siloserver.silo.model.auth.DeviceLoginLookupResponse
import org.siloserver.silo.model.server.ServerContract
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.pairing.PairingEndpoint
import org.siloserver.silo.pairing.PairingMessage
import org.siloserver.silo.pairing.PairingReceiverState
import org.siloserver.silo.pairing.PairingServerStatus
import javax.net.ssl.SSLException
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
    var closed = false
        private set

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

    suspend fun cancelFromTv() {
        inbound.send(PairingMessage.Cancel(reason = "user_cancelled"))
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
        closed = true
        inbound.close()
    }
}

private class FakeCompanionApprover(
    private val matchCodes: Map<String, String> = mapOf("ABCD-0001" to "MATCH-1"),
    private val onApprove: suspend (String) -> Unit = {},
    private val account: String? = "alice",
    private val approveFailure: ApiResult<DeviceLoginDecisionResponse>? = null,
    private val onLookup: suspend (String) -> Unit = {},
    /** The lookup's session binding per code; absent codes have none. */
    private val bindings: Map<String, String> = emptyMap(),
    /** Lookup failures per code. */
    private val lookupFailures: Map<String, ApiResult<DeviceLoginLookupResponse>> = emptyMap(),
) : CompanionDeviceLoginApprover {
    override suspend fun accountName(destination: CompanionPairingDestination): String? =
        if (account == null) null else destination.account.username ?: account

    val lookups = mutableListOf<String>()
    val approvals = mutableListOf<String>()
    val denials = mutableListOf<String>()

    /** Which saved account (server id / account id) approved each code. */
    val approvedWith = mutableListOf<String>()

    override suspend fun lookup(
        destination: CompanionPairingDestination,
        code: String,
    ): ApiResult<DeviceLoginLookupResponse> {
        lookups += code
        onLookup(code)
        lookupFailures[code]?.let { return it }
        return ApiResult.Success(
            DeviceLoginLookupResponse(
                status = "pending",
                userCode = code,
                matchCode = matchCodes[code],
                deviceName = "Living Room",
                devicePlatform = "Android TV",
                binding = bindings[code],
            ),
        )
    }

    override suspend fun approve(
        destination: CompanionPairingDestination,
        code: String,
    ): ApiResult<DeviceLoginDecisionResponse> {
        approvals += code
        approvedWith += destination.key
        approveFailure?.let { return it }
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
    fun tvTimeoutOrCancellationClosesTheAccountChooserWithoutPushingAServer() = runTest {
        for (cancel in listOf(false, true)) {
            val transport = ScriptedPhoneTransport()
            val server = CompanionPairingServer("srv-1", "https://lib.example", "Home")
            val coordinator = CompanionPairingCoordinator(
                serverStore = FakeCompanionServerStore(CompanionPairingServerSnapshot(server.id, listOf(server))),
                deviceLoginApprover = FakeCompanionApprover(),
                transportFactory = { transport },
            )
            var dismissed = false
            val result = coordinator.pair(
                target = CompanionPairingTarget("tv-1", "Living Room", "127.0.0.1", 9999),
                chooseAccounts = {
                    try {
                        delay(180_000)
                        if (cancel) transport.cancelFromTv()
                        transport.close()
                        delay(1_000)
                        error("Chooser still waiting after disconnect")
                    } finally {
                        dismissed = true
                    }
                },
            )
            val message = if (cancel) "Living Room cancelled." else "Living Room closed the connection. Try again."
            assertEquals(EnglishResult.Failed(message), result.inEnglish())
            assertTrue(dismissed)
            assertTrue(transport.sent.isEmpty())
        }
    }

    @Test
    fun activeServerIsPushedAndApprovedWithoutChangingPhoneScope() = runTest {
        val transport = ScriptedPhoneTransport()
        val server = CompanionPairingServer(
            id = "srv-1",
            url = "https://lib.example",
            displayName = "Home",
        )
        val store = FakeCompanionServerStore(
            CompanionPairingServerSnapshot(
                activeServerId = "srv-1",
                servers = listOf(server),
            ),
        )
        val approver = FakeCompanionApprover(
            onApprove = { transport.signIn(server.url) },
        )
        val coordinator = CompanionPairingCoordinator(
            serverStore = store,
            deviceLoginApprover = approver,
            transportFactory = { transport },
        )

        val result = coordinator.pair(target = CompanionPairingTarget("tv-1", "Living Room", "127.0.0.1", 9999))

        assertEquals(CompanionPairingResult.Completed(serverCount = 1), result)
        assertEquals(listOf("ABCD-0001"), approver.lookups)
        assertEquals(listOf("ABCD-0001"), approver.approvals)
        assertTrue(approver.denials.isEmpty())
        assertIs<PairingMessage.PushServer>(transport.sent.first())
        assertIs<PairingMessage.Done>(transport.sent.last())
        assertTrue(transport.closed)
    }

    @Test
    fun multiServerPairingConfirmsFirstMatchThenAutoApprovesWithoutChangingPhoneScope() = runTest {
        val transport = ScriptedPhoneTransport()
        val servers = listOf(
            CompanionPairingServer(
                id = "srv-1",
                url = "https://primary.example",
                displayName = "Primary",
            ),
            CompanionPairingServer(
                id = "srv-2",
                url = "https://secondary.example",
                displayName = "Secondary",
            ),
        )
        val store = FakeCompanionServerStore(
            CompanionPairingServerSnapshot(
                activeServerId = "srv-2",
                servers = servers,
            ),
        )
        val approver = FakeCompanionApprover(
            matchCodes = mapOf(
                "ABCD-0001" to "MATCH-1",
                "ABCD-0002" to "MATCH-2",
            ),
            // Both requests carry the TV session's binding, so the second
            // one is approved on the strength of the first comparison.
            bindings = mapOf("ABCD-0001" to "B", "ABCD-0002" to "B"),
            onApprove = { code ->
                val serverUrl = when (code) {
                    "ABCD-0001" -> "https://secondary.example"
                    "ABCD-0002" -> "https://primary.example"
                    else -> error("Unexpected code $code")
                }
                transport.signIn(serverUrl)
            },
        )
        val coordinator = CompanionPairingCoordinator(
            serverStore = store,
            deviceLoginApprover = approver,
            transportFactory = { transport },
        )
        val confirmations = mutableListOf<CompanionPairingApproval>()

        val result = coordinator.pair(
            target = CompanionPairingTarget("tv-1", "Living Room", "127.0.0.1", 9999),
            chooseAccounts = everyAccount,
            confirmMatch = {
                confirmations += it
                true
            },
        )

        assertEquals(CompanionPairingResult.Completed(serverCount = 2), result)
        assertEquals(listOf("ABCD-0001", "ABCD-0002"), approver.lookups)
        assertEquals(listOf("ABCD-0001", "ABCD-0002"), approver.approvals)
        assertEquals(listOf("Secondary"), confirmations.map { it.serverName })
        assertTrue(approver.denials.isEmpty())
        assertEquals(
            listOf(
                "https://secondary.example",
                "https://primary.example",
            ),
            transport.sent.filterIsInstance<PairingMessage.PushServer>().map { it.serverURL },
        )
        assertIs<PairingMessage.Done>(transport.sent.last())
    }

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
                matchCodes = mapOf("ABCD-0001" to "MATCH-1"),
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
    fun signedOutTvForAServerThisPhoneLacksIsNotOffered() = runTest {
        val coordinator = CompanionPairingCoordinator(
            serverStore = FakeCompanionServerStore(
                CompanionPairingServerSnapshot("srv-1", listOf(CompanionPairingServer("srv-1", "https://lib.example", "Home"))),
            ),
            deviceLoginApprover = FakeCompanionApprover(),
            transportFactory = { error("must not connect") },
            identitySource = object : CompanionServerIdentitySource {
                override suspend fun identity(server: CompanionPairingServer) = "S-HOME"
                override suspend fun endpoints(server: CompanionPairingServer) = null
            },
        )
        val target = CompanionPairingTarget("tv-1", "Den TV", "127.0.0.1", 9999, state = "login", serverIdentity = "S-ELSEWHERE")
        assertEquals(null, coordinator.serverForSignedOutTv(target))
        assertIs<CompanionPairingResult.Failed>(coordinator.pair(target))
        // st filtering: login without srv, and unknown states, are never offered.
        assertEquals(false, target.copy(serverIdentity = null).isOfferable)
        assertEquals(false, target.copy(state = "future").isOfferable)
        assertEquals(true, target.copy(state = null).isOfferable)
        assertEquals(true, target.copy(state = "setup").isOfferable)
    }

    @Test
    fun tvFailureCodeBecomesReadablePhoneCopy() = runTest {
        val transport = object : PairingTransport {
            private val inbound = Channel<PairingMessage>(Channel.UNLIMITED)
            override val incoming: Flow<PairingMessage> = inbound.consumeAsFlow()
            init {
                inbound.trySend(PairingMessage.Hello("Den TV", "tv-1", PairingReceiverState.Setup, listOf(1)))
            }
            override suspend fun send(message: PairingMessage) {
                if (message is PairingMessage.PushServer) {
                    inbound.send(PairingMessage.DeviceStarted(message.serverURL, "ABCD-0001", "MATCH-1"))
                }
            }
            suspend fun fail(url: String) {
                inbound.send(PairingMessage.ServerResult(url, PairingServerStatus.Failed, "unreachable"))
            }
            override fun close() { inbound.close() }
        }
        val server = CompanionPairingServer("srv-1", "https://lib.example", "Home")
        val coordinator = CompanionPairingCoordinator(
            serverStore = FakeCompanionServerStore(CompanionPairingServerSnapshot("srv-1", listOf(server))),
            deviceLoginApprover = FakeCompanionApprover(onApprove = { transport.fail(server.url) }),
            transportFactory = { transport },
        )
        val result = coordinator.pair(CompanionPairingTarget("tv-1", "Den TV", "127.0.0.1", 9999))
        assertEquals(
            EnglishResult.Failed("Den TV can't reach Home. Check the TV's network connection."),
            result.inEnglish(),
        )
    }

    /**
     * The account's name can't be read from the server: the card falls back
     * to the saved username, or "with your account" when there is none, and
     * the person still decides. Nothing is cancelled for it.
     */
    @Test
    fun anUnreadableAccountNameFallsBackInsteadOfStopping() = runTest {
        for (saved in listOf("sam", null)) {
            val transport = ScriptedPhoneTransport()
            val server = CompanionPairingServer(
                id = "srv-1",
                url = "https://lib.example",
                displayName = "Home",
                accounts = listOf(CompanionPairingAccount(id = "acc-1", username = saved, isCurrent = true)),
            )
            val approver = FakeCompanionApprover(account = null, onApprove = { transport.signIn(server.url) })
            val coordinator = CompanionPairingCoordinator(
                serverStore = FakeCompanionServerStore(CompanionPairingServerSnapshot("srv-1", listOf(server))),
                deviceLoginApprover = approver,
                transportFactory = { transport },
            )
            val shown = mutableListOf<CompanionPairingApproval>()

            val result = coordinator.pair(
                target = CompanionPairingTarget("tv-1", "Living Room", "127.0.0.1", 9999),
                confirmMatch = { shown += it; true },
            )

            assertEquals(CompanionPairingResult.Completed(serverCount = 1), result, "saved=$saved")
            assertEquals(saved, shown.single().accountName)
            assertEquals(listOf("ABCD-0001"), approver.approvals)
            assertTrue(transport.sent.none { it is PairingMessage.Cancel })
        }
    }

    /** A TV that refuses the push before starting a sign-in fails the pairing at once, with its reason. */
    @Test
    fun tvRefusingThePushBeforeStartingFailsAtOnceWithItsReason() = runTest {
        val result = pairWithTvThat { inbound, push ->
            inbound.send(PairingMessage.ServerResult(push.serverURL, PairingServerStatus.Failed, "identity_mismatch"))
        }
        assertEquals(
            EnglishResult.Failed("Den TV reached a different server at that address. Nothing was signed in."),
            result.inEnglish(),
        )
    }

    @Test
    fun tvDecliningThePushFailsAtOnceInsteadOfSpinning() = runTest {
        // The TV user picks "Don't allow": the TV sends `cancel` and hangs up.
        val result = pairWithTvThat { inbound, _ ->
            inbound.send(PairingMessage.Cancel(reason = "consent_denied"))
            inbound.close()
        }
        assertEquals(EnglishResult.Failed("Den TV didn't allow it."), result.inEnglish())
    }

    @Test
    fun tvHangingUpMidPushFailsAtOnce() = runTest {
        val result = pairWithTvThat { inbound, _ -> inbound.close() }
        assertEquals(EnglishResult.Failed("Den TV closed the connection. Try again."), result.inEnglish())
    }

    @Test
    fun silentTvTimesOutIntoAFailureNotAStuckCard() = runTest {
        val coordinator = arrayOfNulls<CompanionPairingCoordinator>(1)
        val result = pairWithTvThat(onCoordinator = { coordinator[0] = it }) { _, _ -> }
        assertEquals(EnglishResult.Failed("Den TV stopped responding. Try again."), result.inEnglish())
        assertIs<CompanionPairingStatus.Failed>(coordinator[0]?.status?.value)
    }

    /** The card never shows the server's or the socket's own error text. */
    @Test
    fun failuresAreWordedForPeopleNotCopiedFromTheServerOrSocket() = runTest {
        val server = CompanionPairingServer(id = "srv-1", url = "https://lib.example", displayName = "Home")
        val approveFailures = mapOf(
            ApiResult.Error(410, "device_login_expired", "Device login request has expired.") to
                "The code expired before it was approved. Start again on Living Room.",
            ApiResult.Error(409, "conflict", "Device login request was canceled on the device") to
                "This sign-in request was already approved or declined. Start again on Living Room.",
            // The app's own notice for a server it won't call until updated is kept.
            ApiResult.Error(0, ApiV2Gate.UPDATE_REQUIRED_ERROR, ServerContract.UPDATE_REQUIRED_MESSAGE) to
                ServerContract.UPDATE_REQUIRED_MESSAGE,
        )
        for ((failure, expected) in approveFailures) {
            val transport = ScriptedPhoneTransport()
            val coordinator = CompanionPairingCoordinator(
                serverStore = FakeCompanionServerStore(CompanionPairingServerSnapshot("srv-1", listOf(server))),
                deviceLoginApprover = FakeCompanionApprover(approveFailure = failure),
                transportFactory = { transport },
            )
            val result = coordinator.pair(target = CompanionPairingTarget("tv-1", "Living Room", "127.0.0.1", 9999))
            assertEquals(EnglishResult.Failed(expected), result.inEnglish())
        }

        val lostMidSession = pairWithTvThat { _, _ ->
            throw SSLException("Cannot write application data on closed/failed TLS connection")
        }
        assertEquals(EnglishResult.Failed("Connection to Den TV was lost. Try again."), lostMidSession.inEnglish())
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

    /**
     * The TV cancels while the phone looks its code up: a mismatched code is
     * not denied, and a second server (approved without asking) is not approved.
     */
    @Test
    fun tvCancellingDuringTheLookupApprovesAndDeniesNothing() = runTest {
        val home = CompanionPairingServer("srv-1", "https://lib.example", "Home")
        val cabin = CompanionPairingServer("srv-2", "https://cabin.example", "Cabin")
        // mismatched: the first server's code doesn't match; second: the
        // first server signs in and the TV cancels during the second lookup.
        for (case in listOf("mismatched", "second")) {
            var inbox: Channel<PairingMessage>? = null
            val cancelOn = if (case == "mismatched") "ABCD-0001" else "ABCD-0002"
            val approver = FakeCompanionApprover(
                matchCodes = mapOf("ABCD-0001" to "MATCH-1", "ABCD-0002" to "MATCH-2"),
                onApprove = { code ->
                    if (code == "ABCD-0001") inbox!!.send(PairingMessage.ServerResult(home.url, PairingServerStatus.SignedIn, null))
                },
                onLookup = { code ->
                    if (code == cancelOn) {
                        inbox!!.send(PairingMessage.Cancel(reason = "user_cancelled"))
                        inbox!!.close()
                        delay(10) // the lookup's round trip
                    }
                },
            )
            val result = pairWithTvThat(
                approver = approver,
                servers = listOf(home, cabin),
            ) { inbound, push ->
                inbox = inbound
                val n = if (push.serverURL == home.url) 1 else 2
                val shown = if (case == "mismatched") "MATCH-X" else "MATCH-$n"
                inbound.send(PairingMessage.DeviceStarted(push.serverURL, "ABCD-000$n", shown))
            }
            if (case == "second") {
                // The first server signed in and stays signed in on the TV.
                assertEquals(
                    EnglishResult.Completed(1, listOf(EnglishOutcome("Cabin", "alice", "Den TV cancelled."))),
                    result.inEnglish(),
                    case,
                )
            } else {
                assertEquals(EnglishResult.Failed("Den TV cancelled."), result.inEnglish(), case)
            }
            assertTrue(approver.denials.isEmpty(), case)
            assertEquals(if (case == "second") listOf("ABCD-0001") else emptyList(), approver.approvals, case)
        }
    }

    /** Pairs with a TV whose reaction to the pushed server is [onPush]. */
    private suspend fun pairWithTvThat(
        onCoordinator: (CompanionPairingCoordinator) -> Unit = {},
        approver: CompanionDeviceLoginApprover = FakeCompanionApprover(),
        confirm: suspend (CompanionPairingApproval) -> Boolean = { true },
        servers: List<CompanionPairingServer> = listOf(CompanionPairingServer("srv-1", "https://lib.example", "Home")),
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
            serverStore = FakeCompanionServerStore(CompanionPairingServerSnapshot("srv-1", servers)),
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
}

internal fun CompanionTargetOutcome.inEnglish() = EnglishOutcome(serverName, accountName, failure?.inEnglish())
