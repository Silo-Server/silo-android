package org.siloserver.silo.tv.ui.screens.livetv

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import org.siloserver.silo.tv.ui.focus.TvContentInitialFocusMaxAttempts
import org.siloserver.silo.tv.ui.focus.TvObservedFocusResult
import org.siloserver.silo.tv.ui.focus.requestFocusUntilObserved

/** The header targets Home while denied and Live TV once its tab returns.
 * A missing capability during initial loading is not a denial. */
internal class TvGuideAccessFocus {
    private var denied = false
    private var moved = false

    fun onNavigation() {
        if (denied) moved = true
    }

    fun requestHeader(notAvailable: Boolean, hasLiveTab: Boolean, undoVisible: Boolean = false): Boolean {
        if (notAvailable) {
            if (denied) return false
            denied = true
            moved = false
            return true
        }
        // The guide state and the capability are collected separately.
        if (!denied || !hasLiveTab) return false
        denied = false
        return !moved && !undoVisible
    }
}

/**
 * A control the Live TV screens give focus to, with whether it holds it. A
 * claim is repeated frame by frame until the control is seen focused, so a
 * request made before the control attached is not lost, and one that never
 * lands is reported instead of leaving the remote with nothing to move.
 */
internal class TvFocusClaim {
    val requester = FocusRequester()
    var focused by mutableStateOf(false)
        private set

    /** Attach to the control this claim is for. */
    val modifier: Modifier
        get() = Modifier.focusRequester(requester).onFocusChanged { focused = it.hasFocus }

    /** True once the control holds focus. */
    suspend fun claim(): Boolean = requestFocusUntilObserved(
        maxAttempts = TvContentInitialFocusMaxAttempts,
        awaitAttempt = { withFrameNanos { } },
        requestFocus = requester::requestFocus,
        isFocused = { focused },
    ) == TvObservedFocusResult.Focused
}
