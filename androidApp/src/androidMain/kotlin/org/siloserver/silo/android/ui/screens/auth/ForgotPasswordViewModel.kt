package org.siloserver.silo.android.ui.screens.auth

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.common.i18n.errorText
import org.siloserver.silo.common.i18n.uiText
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.repository.AuthRepository

data class ForgotPasswordUiState(
    val login: String = "",
    val isSending: Boolean = false,
    val error: UiText? = null,
    /** Who the accepted request was for. The server answers alike whether or not an account matched. */
    val sentTo: String? = null,
    /** The server stopped offering resets after the sign-in screen read that it did. */
    val unavailable: Boolean = false,
)

/**
 * "Forgot password?" from sign-in: asks the server to email the account a
 * reset link (silo-server `docs/auth-api.md`, "Self-service password reset").
 * The link opens the server's web page, where the new password is chosen.
 *
 * The request goes to [serverUrl], the address of the saved server [serverId]
 * that offered resets. A notification can open another account while this form
 * is up: nothing is sent then.
 */
class ForgotPasswordViewModel(
    login: String,
    private val serverId: String,
    private val serverUrl: String,
    private val authRepository: AuthRepository,
    private val serverRegistry: ServerRegistry,
) : ViewModel() {
    private val _uiState = MutableStateFlow(ForgotPasswordUiState(login = login.trim()))
    val uiState: StateFlow<ForgotPasswordUiState> = _uiState.asStateFlow()

    fun onLoginChanged(login: String) {
        _uiState.update { it.copy(login = login, error = null) }
    }

    /**
     * A failure leaves the form open to send again, which is harmless: the
     * server mails an account at most one link every few minutes.
     */
    fun send() {
        if (_uiState.value.isSending) return
        val login = _uiState.value.login.trim()
        if (login.isEmpty()) {
            _uiState.update { it.copy(error = uiText(CommonR.string.signIn_forgot_error_loginRequired)) }
            return
        }
        val active = serverRegistry.activeEntry.value
        if (active?.id != serverId || active.url != serverUrl) {
            _uiState.update { it.copy(error = uiText(CommonR.string.signIn_provider_accountChanged)) }
            return
        }
        _uiState.update { it.copy(isSending = true, error = null) }
        viewModelScope.launch {
            val result = authRepository.requestPasswordReset(login, serverUrl)
            _uiState.update {
                val settled = it.copy(isSending = false)
                when {
                    result is ApiResult.Success -> settled.copy(sentTo = login)
                    // Turned off, or the server's email setup went away.
                    result is ApiResult.Error && result.code == 409 -> settled.copy(unavailable = true)
                    result is ApiResult.Error && result.code == 429 ->
                        settled.copy(error = uiText(CommonR.string.signIn_forgot_error_rateLimited))
                    result is ApiResult.NetworkError ->
                        settled.copy(error = uiText(CommonR.string.signIn_error_networkConnection))
                    else -> settled.copy(error = result.errorText(CommonR.string.signIn_forgot_error_failed))
                }
            }
        }
    }
}
