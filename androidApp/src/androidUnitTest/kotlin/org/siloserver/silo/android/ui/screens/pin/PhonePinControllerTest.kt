package org.siloserver.silo.android.ui.screens.pin

import android.app.Application
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.api.PinRequestSummary
import org.siloserver.silo.network.api.PinRequestVerdict
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

private class FakeRequest(name: String = "Alice") : PhonePinRequest {
    var lookupAnswer: ApiResult<PinRequestSummary> = ApiResult.Success(PinRequestSummary("pending", name, "Living Room"))
    var verifyAnswer: suspend () -> ApiResult<PinRequestVerdict> = { ApiResult.Success(PinRequestVerdict(true, "approved")) }
    var lookups = 0
    var checks = 0

    override suspend fun lookup() = lookupAnswer.also { lookups++ }
    override suspend fun verify(pin: String): ApiResult<PinRequestVerdict> {
        checks++
        return verifyAnswer()
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class PhonePinControllerTest {
    private val offline = ApiResult.NetworkError(RuntimeException("offline"))
    private fun error(code: Int, retryAfter: Long? = null) = ApiResult.Error(code, "", "", retryAfterSeconds = retryAfter)

    private fun TestScope.controller() = PhonePinController(backgroundScope, nowMillis = { currentTime })
    private val PhonePinController.step get() = ui.value?.step

    @Test
    fun aRightPinIsDone() = runTest(UnconfinedTestDispatcher()) {
        val controller = controller()
        controller.open { FakeRequest() }
        assertEquals(PhonePinUi(PhonePinStep.Entry(), "Alice", "Living Room"), controller.ui.value)
        controller.submit("1234")
        assertEquals(PhonePinStep.Done, controller.step)
    }

    @Test
    fun eachAnswerHasItsOwnOutcomeAndNoCheckIsRepeated() = runTest(UnconfinedTestDispatcher()) {
        val cases = listOf(
            ApiResult.Success(PinRequestVerdict(false, "pending")) to PhonePinStep.Entry(PhonePinError.Wrong),
            ApiResult.Success(PinRequestVerdict(false, "failed")) to PhonePinStep.Failed,
            error(404) to PhonePinStep.Ended,
            error(422) to PhonePinStep.Entry(PhonePinError.Wrong),
            error(429) to PhonePinStep.Entry(PhonePinError.LimitedLater),
            error(500) to PhonePinStep.Entry(PhonePinError.RequestFailed),
            offline to PhonePinStep.Entry(PhonePinError.RequestFailed),
        )
        for ((answer, expected) in cases) {
            val request = FakeRequest().apply { verifyAnswer = { answer } }
            val controller = controller()
            controller.open { request }
            controller.submit("0000")
            advanceTimeBy(120_000)
            assertEquals(expected, controller.step)
            assertEquals(1, request.checks)
        }
    }

    @Test
    fun aLockoutCountsDownThenLooksAgainBeforeOfferingTheKeypad() = runTest(UnconfinedTestDispatcher()) {
        val request = FakeRequest().apply { verifyAnswer = { error(429, retryAfter = 90) } }
        val controller = controller()
        controller.open { request }
        controller.submit("0000")
        assertEquals(PhonePinStep.Limited(2), controller.step)
        controller.submit("1234")
        assertEquals(1, request.checks, "no try while locked")
        advanceTimeBy(30_001)
        assertEquals(PhonePinStep.Limited(1), controller.step)
        request.lookupAnswer = error(404)
        advanceTimeBy(60_000)
        assertEquals(PhonePinStep.Ended, controller.step)
        assertEquals(2, request.lookups)
    }

    /** The wait's own timer stands still while the phone sleeps. */
    @Test
    fun aLockoutEndsWhileThePhoneSleeps() = runTest(UnconfinedTestDispatcher()) {
        val controller = PhonePinController(backgroundScope)
        controller.open { FakeRequest().apply { verifyAnswer = { error(429, retryAfter = 300) } } }
        controller.submit("0000")
        assertEquals(PhonePinStep.Limited(5), controller.step)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(200))
        advanceTimeBy(1_001)
        assertEquals(PhonePinStep.Limited(2), controller.step)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(100))
        advanceTimeBy(1_001)
        assertEquals(PhonePinStep.Entry(), controller.step)
    }

    @Test
    fun aLookupThatFailsCanBeTriedAgain() = runTest(UnconfinedTestDispatcher()) {
        val request = FakeRequest().apply { lookupAnswer = offline }
        val controller = controller()
        controller.open { request }
        assertEquals(PhonePinStep.Offline, controller.step)
        request.lookupAnswer = error(429)
        controller.tryAgain()
        assertEquals(PhonePinStep.LookupLimited, controller.step)
        request.lookupAnswer = ApiResult.Success(PinRequestSummary("pending", "Alice", "TV"))
        controller.tryAgain()
        assertEquals(PhonePinStep.Entry(), controller.step)
    }

    @Test
    fun aNewRequestReplacesTheOldOneWhoseLateAnswerIsDropped() = runTest(UnconfinedTestDispatcher()) {
        val late = CompletableDeferred<ApiResult<PinRequestVerdict>>()
        val controller = controller()
        controller.open { FakeRequest().apply { verifyAnswer = { late.await() } } }
        controller.submit("1234")
        controller.open { FakeRequest("Bob") }
        late.complete(ApiResult.Success(PinRequestVerdict(true, "approved")))
        runCurrent()
        assertEquals(PhonePinUi(PhonePinStep.Entry(), "Bob", "Living Room"), controller.ui.value)

        controller.close()
        assertNull(controller.ui.value)
        controller.open { null }
        assertNull(controller.ui.value, "handed to the browser")
    }
}
