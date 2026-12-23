package org.siloserver.silo.tv.ui.focus

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class TvObservedFocusPolicyTest {
    @Test
    fun rejectedThrowingAndUnobservedRequestsRetryUntilFocusIsObserved() = runTest {
        var requests = 0
        var focused = false

        val result = requestFocusUntilObserved(
            maxAttempts = 5,
            awaitAttempt = {},
            targetState = { TvFocusTargetState.Ready },
            requestFocus = {
                requests++
                when (requests) {
                    1 -> false
                    2 -> error("detached")
                    // Accepted, but focus never arrives.
                    3 -> true
                    else -> true.also { focused = true }
                }
            },
            isFocused = { focused },
        )

        assertEquals(TvObservedFocusResult.Focused, result)
        assertEquals(4, requests)
    }
}
