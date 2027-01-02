package org.siloserver.silo.common.recovery

import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.siloserver.silo.common.R
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.common.i18n.uiText
import org.siloserver.silo.model.server.ServerEntry
import org.siloserver.silo.repository.SavedServerCheck
import org.siloserver.silo.repository.ServerRecoveryReason

data class ServerRecoveryUiState(
    val reason: ServerRecoveryReason,
    /** The server this page is about; null once it isn't saved any more. */
    val server: ServerEntry? = null,
    /** Another saved server is active now: this warning isn't about the one the app would open. */
    val superseded: Boolean = false,
    val isChecking: Boolean = false,
    /** Why the last Try again didn't help. */
    val message: UiText? = null,
    /** The app can open: the server works again, or the profile's downloads play without it. */
    val recovered: Boolean = false,
) {
    /** The page has nothing more to say: go on to where the app would open now. */
    val isDone: Boolean get() = recovered || superseded

    val isBusy: Boolean get() = isChecking || isDone
}

/**
 * The page for a saved server that answers but can't be used, on phone and TV.
 * It is about the server that was asked ([SavedServerCheck.Recovery.serverId]),
 * whichever becomes active later. Changes nothing that is saved.
 */
class ServerRecoveryViewModel(
    private val problem: SavedServerCheck.Recovery,
    private val servers: StateFlow<List<ServerEntry>>,
    private val activeServerId: StateFlow<String?>,
    private val check: suspend () -> SavedServerCheck,
) : ViewModel() {
    private val _uiState = MutableStateFlow(ServerRecoveryUiState(problem.reason).withServer())
    val uiState: StateFlow<ServerRecoveryUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            merge(servers, activeServerId).collect { _uiState.update { it.withServer() } }
        }
    }

    // Both read now, not as each flow reports it: a server being removed is
    // never seen as one that another replaced.
    private fun ServerRecoveryUiState.withServer(): ServerRecoveryUiState {
        val server = servers.value.firstOrNull { it.id == problem.serverId }
        return copy(server = server, superseded = server != null && activeServerId.value != server.id)
    }

    /** @param opensOffline whether a launch would open now without the server, on this profile's downloads. */
    fun retry(opensOffline: suspend () -> Boolean = { false }) {
        if (_uiState.value.isChecking) return
        _uiState.update { it.copy(isChecking = true, message = null) }
        viewModelScope.launch {
            val result = check()
            val recovered = when (result) {
                SavedServerCheck.Usable, SavedServerCheck.SignInNeeded -> true
                SavedServerCheck.Undecided -> opensOffline()
                is SavedServerCheck.Recovery -> false
            }
            _uiState.update {
                val settled = it.copy(isChecking = false, recovered = recovered)
                when {
                    recovered -> settled
                    result !is SavedServerCheck.Recovery -> settled.copy(message = uiText(R.string.setup_recovery_stillUnreachable))
                    result.reason == it.reason -> settled.copy(message = uiText(it.reason.still))
                    else -> settled.copy(reason = result.reason)
                }
            }
        }
    }

    /** Forget was confirmed: [remove] gets this page's server, unless another one became active after the question. */
    fun forget(remove: (serverId: String) -> Unit) {
        if (activeServerId.value == problem.serverId) remove(problem.serverId)
    }
}

/** The status badge on the server's card. */
@get:StringRes
val ServerRecoveryReason.badge: Int
    get() = when (this) {
        ServerRecoveryReason.NeedsSetup -> R.string.notReady_badge
        ServerRecoveryReason.NotRecognized -> R.string.setup_recovery_badgeNotRecognized
        ServerRecoveryReason.ServerUpdateRequired, ServerRecoveryReason.AppUpdateRequired -> R.string.firstRun_badge_update
    }

@get:StringRes
val ServerRecoveryReason.title: Int
    get() = when (this) {
        ServerRecoveryReason.NeedsSetup -> R.string.setup_notReady_title
        ServerRecoveryReason.NotRecognized -> R.string.setup_recovery_titleNotRecognized
        ServerRecoveryReason.ServerUpdateRequired -> R.string.update_headline
        ServerRecoveryReason.AppUpdateRequired -> R.string.setup_recovery_titleAppUpdate
    }

val ServerRecoveryReason.lead: UiText
    get() = when (this) {
        ServerRecoveryReason.NeedsSetup -> uiText(R.string.setup_recovery_leadNeedsSetup)
        ServerRecoveryReason.NotRecognized -> uiText(R.string.setup_recovery_leadNotRecognized)
        ServerRecoveryReason.ServerUpdateRequired ->
            uiText(R.string.setup_recovery_leadUpdate, uiText(R.string.update_serverRequired))
        ServerRecoveryReason.AppUpdateRequired ->
            uiText(R.string.setup_recovery_leadUpdate, uiText(R.string.update_appRequired))
    }

@get:StringRes
private val ServerRecoveryReason.still: Int
    get() = when (this) {
        ServerRecoveryReason.NeedsSetup -> R.string.notReady_still
        ServerRecoveryReason.NotRecognized -> R.string.setup_recovery_stillNotRecognized
        ServerRecoveryReason.ServerUpdateRequired -> R.string.setup_recovery_stillServerUpdate
        ServerRecoveryReason.AppUpdateRequired -> R.string.setup_recovery_stillAppUpdate
    }
