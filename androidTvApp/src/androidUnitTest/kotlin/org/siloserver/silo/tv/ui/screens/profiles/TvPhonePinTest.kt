package org.siloserver.silo.tv.ui.screens.profiles

import android.app.Application
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import org.siloserver.silo.common.pairing.PairingAdvertisement
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.api.PinRequestApi
import org.siloserver.silo.network.api.PinRequestCapability
import org.siloserver.silo.network.api.PinRequestPoll
import org.siloserver.silo.network.api.PinRequestStarted
import org.siloserver.silo.network.api.PinRequestSummary
import org.siloserver.silo.network.api.PinRequestVerdict
import org.siloserver.silo.pairing.PairingReceiverState
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal class FakePinRequestApi : PinRequestApi {
    var capability: ApiResult<PinRequestCapability> = ApiResult.Success(PinRequestCapability("available"))
    var startAnswer: suspend (Int) -> ApiResult<PinRequestStarted> = { n ->
        ApiResult.Success(PinRequestStarted("r$n", "https://home.example/unlock#code$n", 300, 2))
    }
    var pollAnswer: suspend (id: String) -> ApiResult<PinRequestPoll> = { ApiResult.Success(PinRequestPoll("pending")) }
    var starts = 0
    val cancelled = mutableListOf<String>()

    override suspend fun capability(serverUrl: String) = capability
    override suspend fun start(scope: AuthScopeSnapshot, profileId: String, deviceName: String, devicePlatform: String) =
        startAnswer(++starts)
    override suspend fun poll(scope: AuthScopeSnapshot, id: String) = pollAnswer(id)
    override suspend fun cancel(scope: AuthScopeSnapshot, id: String): ApiResult<Unit> {
        cancelled += id
        return ApiResult.Success(Unit)
    }
    override suspend fun summary(scope: AuthScopeSnapshot, id: String): ApiResult<PinRequestSummary> = error("TV never reads it")
    override suspend fun verify(scope: AuthScopeSnapshot, id: String, pin: String): ApiResult<PinRequestVerdict> = error("TV never checks")
    override suspend fun lookupCodeAt(serverUrl: String, code: String): ApiResult<PinRequestSummary> = error("TV never reads it")
    override suspend fun verifyCodeAt(serverUrl: String, code: String, pin: String): ApiResult<PinRequestVerdict> = error("TV never checks")
}

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class TvPhonePinTest {
    private val api = FakePinRequestApi()
    private val announced = mutableListOf<PairingAdvertisement>()
    private var live = 0
    private var advertiserBusy = false
    private val keys = MutableStateFlow(0)
    private var link: String? = null
    private val scope = AuthScopeSnapshot("server", null, "https://home.example", null)

    private fun TestScope.phonePin() = TvPhonePin(
        api = api,
        captureScope = { scope },
        identityOf = { "S-HOME" },
        announce = { if (advertiserBusy) null else { announced += it; live++; announced.size.toLong() } },
        stopAnnouncing = { live-- },
        deviceName = { "Living Room TV" },
        cleanup = backgroundScope,
        nowMillis = { currentTime },
    )

    private fun TestScope.ask(phone: TvPhonePin = phonePin()) =
        backgroundScope.async { phone.awaitAnswer("p1", keys.map { false }) { link = it } }

    private fun TestScope.after(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    @Test
    fun `an approved request returns its token once and is cancelled`() = runTest {
        val answer = ask()
        after(0)
        assertEquals("https://home.example/unlock#code1", link)
        api.pollAnswer = { ApiResult.Success(PinRequestPoll("approved", 2, "proof")) }
        after(2_000)
        assertEquals("proof", answer.await()?.profileToken)
        runCurrent()
        assertNull(link)
        assertEquals(listOf("r1"), api.cancelled)
    }

    @Test
    fun `an ended request is replaced after a pause and never in a fast loop`() = runTest {
        val ends = listOf<ApiResult<PinRequestPoll>>(
            ApiResult.Success(PinRequestPoll("failed")),
            ApiResult.Success(PinRequestPoll("expired")),
            ApiResult.Error(404, "not_found", "gone"),
        )
        api.pollAnswer = { ends[(it.drop(1).toInt() - 1) % ends.size] }
        ask()
        after(2_000)
        assertNull(link, "a dead code is not left on screen")
        after(4_900)
        assertEquals(1, api.starts)
        after(100)
        assertEquals(2, api.starts)
        after(60_000)
        assertTrue(api.starts in 3..11, "${api.starts} starts in about a minute")
    }

    @Test
    fun `an unreachable server keeps the code until it expires`() = runTest {
        api.pollAnswer = { ApiResult.NetworkError(RuntimeException("offline")) }
        ask()
        after(299_000)
        assertEquals(1, api.starts)
        assertEquals("https://home.example/unlock#code1", link)
        after(1_000)
        assertNull(link)
        after(5_000)
        assertEquals("https://home.example/unlock#code2", link)
    }

    @Test
    fun `a poll that hangs doesn't keep an expired code up`() = runTest {
        api.pollAnswer = {
            if (currentTime >= 298_000) awaitCancellation()
            ApiResult.Success(PinRequestPoll("pending"))
        }
        ask()
        after(299_000)
        assertEquals("https://home.example/unlock#code1", link)
        assertEquals(1, live)
        after(1_000)
        assertNull(link)
        assertEquals(0, live)
    }

    /** The wait's own timer stands still while the TV sleeps. */
    @Test
    fun `a code that ran out while the TV slept goes when it wakes`() = runTest {
        api.pollAnswer = { ApiResult.NetworkError(RuntimeException("no network yet")) }
        val sleeping = TvPhonePin(api, { scope }, { "S-HOME" }, { null }, {}, { "Living Room TV" }, backgroundScope)
        ask(sleeping)
        after(0)
        assertEquals("https://home.example/unlock#code1", link)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(300))
        after(2_000)
        assertNull(link)
    }

    @Test
    fun `a server that takes no PINs from phones leaves the prompt alone`() = runTest {
        for (state in listOf("disabled", "not_configured", "unsupported")) {
            api.capability = ApiResult.Success(PinRequestCapability(state))
            assertNull(ask().await())
        }
        api.capability = ApiResult.Error(404, "not_found", "older server")
        assertNull(ask().await())
        api.capability = ApiResult.Success(PinRequestCapability("available"))
        api.startAnswer = { ApiResult.Error(404, "not_found", "no PIN") }
        assertNull(ask().await())
        assertEquals(1, api.starts)
        assertNull(link)
    }

    @Test
    fun `a request that can't start shows nothing and is tried again later`() = runTest {
        for (failure in listOf(ApiResult.Error(503, "unavailable", ""), ApiResult.NetworkError(RuntimeException("offline")))) {
            var shown = false
            api.starts = 0
            api.startAnswer = { failure }
            val asking = backgroundScope.async { phonePin().awaitAnswer("p1", keys.map { false }) { shown = shown || it != null } }
            after(20_000)
            assertEquals(2, api.starts)
            assertFalse(shown)
            assertEquals(0, live)
            asking.cancel()
        }
    }

    @Test
    fun `leaving the prompt cancels the request, even one still starting`() = runTest {
        val phone = phonePin()
        val first = ask(phone)
        after(0)
        first.cancel()
        runCurrent()
        assertNull(link)
        assertEquals(listOf("r1"), api.cancelled)

        val gate = CompletableDeferred<Unit>()
        api.startAnswer = { n ->
            if (n == 2) gate.await()
            ApiResult.Success(PinRequestStarted("r$n", "https://home.example/unlock#code$n", 300, 2))
        }
        val second = ask(phone)
        after(0)
        second.cancel()
        // Reopened while the abandoned start is in flight: the next waits for
        // it, or the late one would replace it on the server.
        ask(phone)
        after(0)
        assertEquals(2, api.starts)
        gate.complete(Unit)
        runCurrent()
        assertEquals("https://home.example/unlock#code3", link)
        assertEquals(listOf("r1", "r2"), api.cancelled)
    }

    @Test
    fun `phones hear of it after three quiet seconds and not while someone types`() = runTest {
        val answer = ask()
        after(2_900)
        assertEquals(0, live)
        keys.value++
        after(2_900)
        assertEquals(0, live)
        after(100)
        assertEquals(1, live)
        val said = announced.single()
        assertEquals(PairingReceiverState.Pin, said.state)
        assertEquals("S-HOME", said.serverIdentity)
        assertEquals("r1", said.requestId)

        keys.value++
        runCurrent()
        assertEquals(0, live)
        after(3_000)
        assertEquals(1, live)
        answer.cancel()
        runCurrent()
        assertEquals(0, live)
    }

    @Test
    fun `a request that ends takes its announcement with it, and a busy advertiser is left alone`() = runTest {
        api.pollAnswer = { ApiResult.Success(PinRequestPoll(if (currentTime >= 4_000) "failed" else "pending")) }
        ask()
        after(3_500)
        assertEquals(1, live)
        after(500)
        assertEquals(0, live)
        advertiserBusy = true
        api.pollAnswer = { ApiResult.Success(PinRequestPoll("pending")) }
        after(20_000)
        assertEquals(1, announced.size)
        assertEquals("https://home.example/unlock#code2", link)
    }
}
