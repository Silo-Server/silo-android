package org.siloserver.silo.repository

import kotlin.test.assertNotEquals
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.model.auth.RECENT_SECOND_FACTOR_REQUIRED
import org.siloserver.silo.model.auth.SecondFactorAnswer
import org.siloserver.silo.model.auth.SecondFactorChallenge
import org.siloserver.silo.model.auth.WRONG_SECOND_FACTOR_CODE
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot

@OptIn(ExperimentalCoroutinesApi::class)
class RecentSecondFactorTest {
    private val home = AuthScopeSnapshot.profileless("home", "https://home.example", identityGeneration = 1L)
    private val stale = ApiResult.Error(
        403, RECENT_SECOND_FACTOR_REQUIRED, "", secondFactor = SecondFactorChallenge(methods = listOf("totp", "recovery_code")),
    )

    private class Fixture(var active: AuthScopeSnapshot?) {
        val verified = mutableListOf<Pair<AuthScopeSnapshot, SecondFactorAnswer>>()
        var answer: ApiResult<Unit> = ApiResult.Success(Unit)
        val factor = RecentSecondFactor(verify = { scope, sent -> verified += scope to sent; answer }, currentScope = { active }, nowMillis = { 0 })
        var actions = 0
        var actionAnswers = ArrayDeque<ApiResult<String>>()

        suspend fun act(): ApiResult<String> { actions++; return actionAnswers.removeFirst() }
        fun enter(code: String) { factor.onCodeChanged(code); factor.submit(); factor.submit() }
    }

    private fun fixture(vararg answers: ApiResult<String>) = Fixture(home).apply { actionAnswers.addAll(answers) }

    @Test
    fun aFreshStepRepeatsTheActionOnce() = runTest {
        // The second refusal is shown, not asked about again.
        val f = fixture(stale, stale)
        val result = async { f.factor.run(home, action = f::act) }
        runCurrent()
        assertNotNull(f.factor.prompt.value)
        f.answer = ApiResult.Error(422, WRONG_SECOND_FACTOR_CODE, "")
        f.enter("111111"); runCurrent()
        assertEquals(1, f.actions, "a wrong code repeats nothing")
        f.answer = ApiResult.Success(Unit)
        f.enter("222222"); runCurrent()

        assertEquals(stale, result.await())
        assertEquals(2, f.actions)
        assertEquals(listOf("111111", "222222"), f.verified.map { it.second.code }, "each code is sent once")
        assertEquals(setOf(home), f.verified.map { it.first }.toSet())
        assertNull(f.factor.prompt.value)
    }

    @Test
    fun cancelingSendsNothingEvenWhileACodeIsChecked() = runTest {
        val f = fixture(stale)
        val checking = CompletableDeferred<Unit>()
        val factor = RecentSecondFactor({ _, _ -> checking.await(); ApiResult.Success(Unit) }, { home }, nowMillis = { 0 })
        val result = async { factor.run(home, action = f::act) }
        runCurrent()
        factor.onCodeChanged("123456"); factor.submit(); runCurrent()
        factor.cancel(); runCurrent()
        checking.complete(Unit); runCurrent()

        assertEquals("second_factor_canceled", assertIs<ApiResult.Error>(result.await()).error)
        assertEquals(1, f.actions)
        assertNull(factor.prompt.value)
    }

    @Test
    fun anActionNobodyWaitsForClosesThePrompt() = runTest {
        val f = fixture(stale)
        val gone = CompletableDeferred<Unit>()
        val result = async { f.factor.run(home, abandoned = { gone.await() }, action = f::act) }
        runCurrent()
        assertNotNull(f.factor.prompt.value)
        gone.complete(Unit); runCurrent()
        assertIs<ApiResult.Error>(result.await())
        assertNull(f.factor.prompt.value)
        assertEquals(1, f.actions)
    }

    @Test
    fun anActionOfTheOpenAccountIsNotRepeatedAsAnotherOne() = runTest {
        val f = fixture(stale)
        val result = async { f.factor.run(scope = null, action = f::act) }
        runCurrent()
        f.active = AuthScopeSnapshot.profileless("cabin", "https://cabin.example", identityGeneration = 2L)
        f.enter("123456"); runCurrent()
        assertIs<ApiResult.Error>(result.await())
        assertEquals(1, f.actions)
    }

    @Test
    fun otherAnswersAskForNothing() = runTest {
        val done = ApiResult.Success("done")
        assertEquals(done, fixture(done).let { it.factor.run(home, action = it::act) })
        // Only methods this app can't ask for: refused with its own words.
        val unknown = stale.copy(secondFactor = SecondFactorChallenge(methods = listOf("passkey")))
        val f = fixture(unknown)
        assertNotNull(assertIs<ApiResult.Error>(f.factor.run(home, action = f::act)).text)
        assertNull(f.factor.prompt.value)
    }

    /** The answer is on its way back on another thread while the prompt closes. */
    @Test
    fun anAnswerThatComesAfterCancelingDoesNotBringThePromptBack() = runTest {
        val f = fixture(stale)
        val checking = MutableStateFlow(false)
        val answered = MutableStateFlow(false)
        val factor = RecentSecondFactor(
            verify = { _, _ ->
                checking.value = true
                // No suspension: cancelling can't stop an answer that is already here.
                while (!answered.value) Unit
                ApiResult.Error(422, WRONG_SECOND_FACTOR_CODE, "")
            },
            currentScope = { home },
            nowMillis = { 0 },
        )
        withContext(Dispatchers.Default) {
            val result = async { factor.run(home, action = f::act) }
            factor.prompt.first { it != null }
            factor.onCodeChanged("123456"); factor.submit()
            checking.first { it }
            factor.cancel()
            factor.prompt.first { it == null }
            answered.value = true
            assertIs<ApiResult.Error>(result.await())
        }
        assertNull(factor.prompt.value)
    }

    @Test
    fun aQueuedActionThatIsGoneByItsTurnNeverAsks() = runTest {
        val first = fixture(stale)
        val second = fixture(stale)
        val gone = CompletableDeferred<Unit>()
        val waiting = async { first.factor.run(home, action = first::act) }
        runCurrent()
        val queued = async { first.factor.run(home, abandoned = { gone.await() }, action = second::act) }
        runCurrent()
        val seen = promptsFrom(first.factor)
        gone.complete(Unit); runCurrent()
        first.factor.cancel(); runCurrent()
        assertIs<ApiResult.Error>(waiting.await())
        assertIs<ApiResult.Error>(queued.await())
        assertEquals(1, seen.count { it }, "only the first action's prompt")
        assertEquals(1, second.actions)
    }

    @Test
    fun anActionLeftBeforeItsFirstRefusalNeverAsks() = runTest {
        val f = fixture(stale)
        val gone = CompletableDeferred<Unit>()
        val refusal = CompletableDeferred<Unit>()
        val seen = promptsFrom(f.factor)
        val result = async { f.factor.run(home, abandoned = { gone.await() }) { refusal.await(); f.act() } }
        runCurrent()
        gone.complete(Unit); refusal.complete(Unit); runCurrent()
        assertIs<ApiResult.Error>(result.await())
        assertEquals(listOf(false), seen)
        assertEquals(1, f.actions)
    }

    /** Whether a prompt was open, each time that changed. */
    private fun TestScope.promptsFrom(factor: RecentSecondFactor) = mutableListOf<Boolean>().also { seen ->
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { factor.prompt.collect { seen += it != null } }
    }

    /** The server refusing again after a good code is another answer than an app that can't ask. */
    @Test
    fun noKnownMethodIsTheAppsOwnAnswer() = runTest {
        val f = fixture(stale.copy(secondFactor = SecondFactorChallenge(methods = listOf("passkey"))))
        assertNotEquals(RECENT_SECOND_FACTOR_REQUIRED, assertIs<ApiResult.Error>(f.factor.run(home, action = f::act)).error)
    }
}
