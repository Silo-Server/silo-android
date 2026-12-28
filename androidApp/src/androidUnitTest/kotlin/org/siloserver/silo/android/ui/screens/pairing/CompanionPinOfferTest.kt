package org.siloserver.silo.android.ui.screens.pairing

import android.app.Application
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.siloserver.silo.android.ui.screens.pin.FakePinSummaryApi
import org.siloserver.silo.android.ui.screens.pin.PhonePinController
import org.siloserver.silo.android.ui.screens.pin.PhonePinRequests
import org.siloserver.silo.android.ui.screens.pin.PhonePinStep
import org.siloserver.silo.common.pairing.CompanionDeviceLoginApprover
import org.siloserver.silo.common.pairing.CompanionPairingAccount
import org.siloserver.silo.common.pairing.CompanionPairingCoordinator
import org.siloserver.silo.common.pairing.CompanionPairingNsdBrowser
import org.siloserver.silo.common.pairing.CompanionPairingServer
import org.siloserver.silo.common.pairing.CompanionPairingServerSnapshot
import org.siloserver.silo.common.pairing.CompanionPairingServerStore
import org.siloserver.silo.common.pairing.CompanionPairingTarget
import org.siloserver.silo.common.pairing.CompanionPairingTransports
import org.siloserver.silo.common.pairing.CompanionServerIdentitySource
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.DefaultIdentityTransitionBarrier
import org.siloserver.silo.network.SiloAuthUnavailableException
import org.siloserver.silo.network.api.PinRequestSummary
import org.siloserver.silo.pairing.PairingEndpoint
import java.lang.reflect.Proxy
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** When the nearby card for a TV asking for a PIN shows, and when it goes. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class CompanionPinOfferTest {
    private val main = UnconfinedTestDispatcher()
    private val nearby = MutableStateFlow<List<CompanionPairingTarget>>(emptyList())
    private val pending = ApiResult.Success(PinRequestSummary("pending", "Alice", "Living Room"))
    private val api = FakePinSummaryApi().apply { answers["home/alex"] = pending }
    private val setupTv = CompanionPairingTarget("tv-2", "Den", "192.168.1.8", 2, state = "setup")

    private var beforeIdentity: suspend () -> Unit = {}

    private fun pinTv(request: Int = 1, session: String = "s1") = CompanionPairingTarget(
        "tv-1", "A made-up name", "192.168.1.9", 1, state = "pin", sessionId = session, serverIdentity = "S-home",
        requestId = "0b0f6a52-6f0e-4d0c-9d53-2f6f3c1d7a1$request",
    )

    @BeforeTest fun setUp() = Dispatchers.setMain(main)

    @AfterTest fun tearDown() = Dispatchers.resetMain()

    private fun viewModel(controller: PhonePinController): CompanionPairingViewModel {
        val server = CompanionPairingServer("home", "https://home.example", "Home", accounts = listOf(CompanionPairingAccount("alex", "alex")))
        val store = object : CompanionPairingServerStore {
            override suspend fun snapshot() = CompanionPairingServerSnapshot("home", listOf(server))
        }
        val source = object : CompanionServerIdentitySource {
            override suspend fun identity(server: CompanionPairingServer): String {
                beforeIdentity()
                return "S-home"
            }
            override suspend fun endpoints(server: CompanionPairingServer): List<PairingEndpoint>? = null
        }
        val approver = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(CompanionDeviceLoginApprover::class.java)) { _, _, _ -> error("unused") }
            as CompanionDeviceLoginApprover
        return CompanionPairingViewModel(
            browser = CompanionPairingNsdBrowser(RuntimeEnvironment.getApplication()),
            coordinator = CompanionPairingCoordinator(store, approver, CompanionPairingTransports, source),
            serverStore = store,
            pinRequests = PhonePinRequests(api, source, DefaultIdentityTransitionBarrier()) { null },
            phonePin = controller,
            nearby = nearby,
        )
    }

    private fun onVirtualTime(body: suspend TestScope.(CompanionPairingViewModel, PhonePinController) -> Unit) =
        runTest(StandardTestDispatcher(main.scheduler)) {
            val controller = PhonePinController(backgroundScope)
            val viewModel = viewModel(controller)
            backgroundScope.launch(main) { viewModel.offers.collect {} }
            testScheduler.runCurrent()
            body(viewModel, controller)
        }

    private val CompanionPairingViewModel.cards get() = offers.value.map { it.pin?.summary?.deviceName ?: it.target.name }

    @Test
    fun theCardNamesTheTvAsTheServerDoesAndGoesWhenTheRequestEnds() = onVirtualTime { viewModel, _ ->
        nearby.value = listOf(pinTv(), setupTv)
        assertEquals(listOf("Living Room", "Den"), viewModel.cards)
        api.answers["home/alex"] = ApiResult.Success(PinRequestSummary("approved", "Alice", "Living Room"))
        testScheduler.advanceTimeBy(5_001)
        assertEquals(listOf("Den"), viewModel.cards)
        // Over for good: nothing asks about it again.
        val asked = api.asked.size
        testScheduler.advanceTimeBy(60_000)
        assertEquals(asked, api.asked.size)
    }

    @Test
    fun networkTroubleKeepsTheCard() = onVirtualTime { viewModel, _ ->
        nearby.value = listOf(pinTv())
        val troubles = listOf(
            ApiResult.NetworkError(RuntimeException("offline")),
            ApiResult.Error(503, "", ""),
            ApiResult.NetworkError(SiloAuthUnavailableException(SiloAuthUnavailableException.PROVIDER_UNAVAILABLE)),
        )
        for (trouble in troubles) {
            api.answers["home/alex"] = trouble
            testScheduler.advanceTimeBy(5_001)
            assertEquals(listOf("Living Room"), viewModel.cards, "$trouble")
        }
        api.answers["home/alex"] = ApiResult.Success(PinRequestSummary("approved", "Alice", "Living Room"))
        testScheduler.advanceTimeBy(5_001)
        assertEquals(emptyList(), viewModel.cards)
    }

    @Test
    fun theCardGoesWhenItsAccountIsSignedOut() = onVirtualTime { viewModel, _ ->
        val signedOut = listOf(
            ApiResult.Error(401, "unauthorized", ""),
            ApiResult.NetworkError(SiloAuthUnavailableException(SiloAuthUnavailableException.REQUIRED_AUTH_UNAVAILABLE)),
            ApiResult.NetworkError(SiloAuthUnavailableException(SiloAuthUnavailableException.CREDENTIALS_REPUDIATED)),
            ApiResult.Error(403, "forbidden", ""),
        )
        for ((request, answer) in signedOut.withIndex()) {
            api.answers["home/alex"] = pending
            nearby.value = listOf(pinTv(request))
            assertEquals(listOf("Living Room"), viewModel.cards)
            api.answers["home/alex"] = answer
            testScheduler.advanceTimeBy(5_001)
            assertEquals(emptyList(), viewModel.cards, "$answer")
        }
    }

    @Test
    fun theCardGoesWithTheTvsRecord() = onVirtualTime { viewModel, _ ->
        nearby.value = listOf(pinTv())
        assertEquals(listOf("Living Room"), viewModel.cards)
        nearby.value = emptyList()
        assertEquals(emptyList(), viewModel.cards)
    }

    @Test
    fun theCardGoesWithItsTvWhileAnotherTvsLookupHangs() = onVirtualTime { viewModel, _ ->
        nearby.value = listOf(pinTv(), setupTv)
        assertEquals(listOf("Living Room", "Den"), viewModel.cards)
        api.beforeSummary = { awaitCancellation() }
        nearby.value = listOf(pinTv(request = 2))
        assertEquals(emptyList(), viewModel.cards)
    }

    @Test
    fun theCardGoesWithItsTvWhileASignedOutTvsServerHangs() = onVirtualTime { viewModel, _ ->
        nearby.value = listOf(pinTv(), setupTv)
        beforeIdentity = { awaitCancellation() }
        nearby.value = listOf(setupTv, setupTv.copy(deviceId = "tv-3", state = "login", serverIdentity = "S-home"))
        assertEquals(listOf("Den"), viewModel.cards)
    }

    @Test
    fun notNowHidesThisRequestOnly() = onVirtualTime { viewModel, _ ->
        nearby.value = listOf(pinTv())
        viewModel.dismiss(viewModel.offers.value.single().target)
        assertEquals(emptyList(), viewModel.cards)
        nearby.value = listOf(pinTv(session = "s2"))
        assertEquals(emptyList(), viewModel.cards, "the same request, announced again")
        nearby.value = listOf(pinTv(request = 2, session = "s3"))
        assertEquals(listOf("Living Room"), viewModel.cards)
    }

    @Test
    fun anAccountTheServerRefusesSeesNothing() = onVirtualTime { viewModel, _ ->
        api.answers.clear()
        nearby.value = listOf(pinTv())
        testScheduler.advanceTimeBy(20_000)
        assertEquals(emptyList(), viewModel.cards)
        assertEquals(1, api.asked.size)
    }

    @Test
    fun enterPinOpensTheKeypadForThatRequest() = onVirtualTime { viewModel, controller ->
        nearby.value = listOf(pinTv())
        viewModel.pair(viewModel.offers.value.single())
        testScheduler.runCurrent()
        assertEquals(PhonePinStep.Entry(), controller.ui.value?.step)
        assertEquals("Alice", controller.ui.value?.profileName)
        controller.close()
    }
}
