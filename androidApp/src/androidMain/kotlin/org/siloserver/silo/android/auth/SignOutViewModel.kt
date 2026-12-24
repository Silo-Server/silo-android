package org.siloserver.silo.android.auth

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Runs the active account's sign-out for every page that offers it. It waits
 * on the network, and meanwhile the person can leave that page or Android can
 * recreate the activity (a new font size does). Neither may stop the sign-out
 * or lose its result, so this lives as long as the activity.
 */
class SignOutViewModel(private val teardown: SignOutTeardown) : ViewModel() {
    private val _signedOut = MutableStateFlow(false)

    /** True from the sign-out until [onPagesClosed]: the pages of the account that left are still open. */
    val signedOut: StateFlow<Boolean> = _signedOut.asStateFlow()

    fun signOut(removeServer: Boolean) {
        viewModelScope.launch {
            if (if (removeServer) teardown.signOutAndRemoveServer() else teardown.signOut()) _signedOut.value = true
        }
    }

    fun onPagesClosed() {
        _signedOut.value = false
    }
}
