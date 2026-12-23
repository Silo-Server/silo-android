package org.siloserver.silo.viewmodel

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.siloserver.silo.model.auth.PasswordRequirements
import org.siloserver.silo.model.auth.User
import org.siloserver.silo.network.ApiResult
import androidx.lifecycle.viewModelScope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * silo-android#663: an account holding a temporary password signed in, then
 * saw "Failed to load profiles" with no way forward. The app now replaces the
 * password, refreshes the session so the server lifts its restriction, and
 * only then continues to profiles.
 */
class PasswordChangeViewModelTest {

    private class FakeAccount(
        /** Each read takes the next answer; the last one repeats. Null = unreadable. */
        var reads: MutableList<Boolean?> = mutableListOf(true),
        var change: ApiResult<Unit> = ApiResult.Success(Unit),
        var refreshes: MutableList<Boolean> = mutableListOf(true),
    ) : TemporaryPasswordAccount {
        val calls = mutableListOf<String>()

        override suspend fun readAccount(): ApiResult<User> {
            calls += "read"
            val required = if (reads.size > 1) reads.removeAt(0) else reads.single()
            return if (required == null) {
                ApiResult.NetworkError(RuntimeException("offline"))
            } else {
                ApiResult.Success(User("1", "member", "m@example.test", "user", passwordChangeRequired = required))
            }
        }

        override suspend fun passwordRequirements() = PasswordRequirements(minimumLength = 10, maximumBytes = 72)

        override suspend fun changePassword(current: String, new: String): ApiResult<Unit> {
            calls += "change"
            return change
        }

        override suspend fun refreshSessionAfterPasswordChange(): Boolean {
            calls += "refresh"
            return if (refreshes.size > 1) refreshes.removeAt(0) else refreshes.single()
        }
    }

    private suspend fun TestScope.withModel(account: FakeAccount, block: suspend (PasswordChangeViewModel) -> Unit) {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val model = PasswordChangeViewModel(account)
        try {
            block(model)
        } finally {
            model.viewModelScope.coroutineContext[Job]?.cancelAndJoin()
            Dispatchers.resetMain()
        }
    }

    private fun PasswordChangeViewModel.fill() {
        onCurrentPasswordChanged("temporary")
        onNewPasswordChanged("a-new-password")
        onConfirmationChanged("a-new-password")
    }

    /**
     * The password changed but the refresh never finished, and the app
     * relaunched. The temporary password no longer works, so the screen only
     * refreshes the session.
     */
    @Test
    fun anAlreadyChangedPasswordOnlyRefreshesTheSession() = runTest {
        val account = FakeAccount(reads = mutableListOf(false))
        withModel(account) { model ->
            assertEquals(listOf("read", "refresh"), account.calls)
            assertTrue(model.uiState.value.finished)
        }
    }

    /** Saved, but the refresh failed: the form stays closed and Try again only refreshes. */
    @Test
    fun aFailedRefreshOffersARetryThatDoesNotResend() = runTest {
        val account = FakeAccount(refreshes = mutableListOf(false, true))
        withModel(account) { model ->
            model.fill()
            model.submit()
            assertEquals(PasswordChangePhase.RefreshFailed(retrying = false), model.uiState.value.phase)
            assertFalse(model.uiState.value.finished)

            model.submit()
            model.refreshAgain()

            assertEquals(listOf("read", "change", "refresh", "refresh"), account.calls)
            assertTrue(model.uiState.value.finished)
        }
    }

    /** The server saved the password but the answer was lost: sign-in continues. */
    @Test
    fun aLostAnswerAfterTheChangeLandedContinuesSignIn() = runTest {
        val account = FakeAccount(
            reads = mutableListOf(true, false),
            change = ApiResult.NetworkError(RuntimeException("connection lost")),
        )
        withModel(account) { model ->
            model.fill()
            model.submit()
            assertEquals(listOf("read", "change", "read", "refresh"), account.calls)
            val state = model.uiState.value
            assertTrue(state.finished)
            assertNull(state.error)
            assertEquals("", state.newPassword)
        }
    }

    /** Nobody knows whether it changed: the form stays closed and Try again re-reads, never resends. */
    @Test
    fun anUnconfirmedChangeChecksTheAccountInsteadOfResending() = runTest {
        val account = FakeAccount(
            reads = mutableListOf(true, null, false),
            change = ApiResult.NetworkError(RuntimeException("connection lost")),
        )
        withModel(account) { model ->
            model.fill()
            model.submit()
            assertEquals(PasswordChangePhase.Unconfirmed(checking = false), model.uiState.value.phase)
            model.submit()
            assertEquals(1, account.calls.count { it == "change" })

            model.recheck()

            assertEquals(1, account.calls.count { it == "change" })
            assertEquals(listOf("read", "change", "read", "read", "refresh"), account.calls)
            assertTrue(model.uiState.value.finished)
        }
    }
}
