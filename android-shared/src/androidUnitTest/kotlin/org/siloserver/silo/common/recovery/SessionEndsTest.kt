package org.siloserver.silo.common.recovery

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.network.TokenManagerImpl

@OptIn(ExperimentalCoroutinesApi::class)
class SessionEndsTest {
    /** The launch's own requests can end the session while the splash still plays. */
    @Test
    fun aSessionThatEndedBeforeAnyScreenListenedIsStillHeardOf() = runTest(UnconfinedTestDispatcher()) {
        val tokens = TokenManagerImpl().apply { saveTokens("access", "refresh", 3600) }
        tokens.invalidateSession()
        assertEquals(1, heard(tokens, startedSignedIn = true))
        assertEquals(0, heard(tokens, startedSignedIn = false), "the launch already chose sign-in")
    }

    private fun TestScope.heard(tokens: TokenManagerImpl, startedSignedIn: Boolean): Int {
        var count = 0
        backgroundScope.launch { tokens.sessionEnds(startedSignedIn).collect { count++ } }.cancel()
        return count
    }
}
