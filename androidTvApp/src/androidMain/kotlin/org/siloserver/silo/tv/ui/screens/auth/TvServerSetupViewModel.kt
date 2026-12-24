package org.siloserver.silo.tv.ui.screens.auth

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.discovery.DiscoveredServer
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.common.network.CleartextConsentStore
import org.siloserver.silo.common.network.SecureOriginResolver
import org.siloserver.silo.common.network.ServerSetupScheme
import org.siloserver.silo.common.network.ServerSetupValidationException
import org.siloserver.silo.common.network.buildServerSetupCandidateUrls
import org.siloserver.silo.common.network.serverSetupUsesCleartext
import org.siloserver.silo.common.network.cleartextOrigin
import org.siloserver.silo.model.auth.SetupStatusResponse
import org.siloserver.silo.model.auth.SignupStatusResponse
import org.siloserver.silo.model.server.ServerContract
import org.siloserver.silo.network.apiv2.ApiV2Probe
import org.siloserver.silo.network.apiv2.ApiV2ProbeResult
import org.siloserver.silo.repository.CONTRACT_PROVEN_BY_V2_RESPONSE
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.repository.AuthRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class TvServerSetupUiState(
    val serverUrl: String = "",
    /** Advanced options: the protocol and port to try, as on Apple TV. */
    val selectedScheme: ServerSetupScheme = ServerSetupScheme.Auto,
    val port: String = "",
    val showsAdvancedOptions: Boolean = false,
    val isLoading: Boolean = false,
    /** The server answered and is being saved: too late to cancel. */
    val isSaving: Boolean = false,
    val error: UiText? = null,
    /** Destination after a successful server probe; consumed by the screen. */
    val navigateTo: TvServerSetupDestination? = null,
    val pendingCleartextUrl: String? = null,
    /** The found server being connected to, so its row can show progress while [isLoading]. */
    val connectingServerUrl: String? = null,
    /** A failure connecting to a found server; shown beside the found list, not on the address field. */
    val discoveryError: UiText? = null,
) {
    /** True when the entered address will connect over unencrypted HTTP.
     *  Informational only — does not block LAN/IP connections. */
    val usesCleartext: Boolean get() = serverSetupUsesCleartext(serverUrl, selectedScheme, port)
}

/**
 * Where the URL probe lands the user. Mirrors the phone's
 * `ServerSetupDestination` so the TV flow matches the gold-standard logic:
 *
 *  - [Setup]   the server has no admin yet → first-admin creation form.
 *  - [Login]   the server is ready → sign-in. `signupEnabled` decides whether
 *              the login screen offers a "Create account" affordance.
 */
sealed class TvServerSetupDestination {
    data object Setup : TvServerSetupDestination()
    data class Login(val signupEnabled: Boolean) : TvServerSetupDestination()

    /** A saved server this TV is still signed in to: straight to its profiles. */
    data object Profiles : TvServerSetupDestination()
}

internal sealed class TvServerSetupProbeResult {
    data class Success(
        val serverUrl: String,
        val destination: TvServerSetupDestination,
        /** Verdict of the v2 contract probe, or null when no probe ran / it failed without a verdict. */
        val contract: ServerContract? = null,
    ) : TvServerSetupProbeResult()

    data class Failure(val message: UiText) : TvServerSetupProbeResult()
}

/**
 * TV variant of the phone app's `ServerSetupViewModel`.
 *
 * Probes the entered server and routes to the matching flow:
 *  1. needs setup → first-admin creation ([TvSetupScreen]).
 *  2. set up → login ([TvLoginScreen]); signup availability is forwarded so
 *     the login screen can surface the invite-code signup ([TvSignupScreen]).
 *
 * Parity note: earlier TV builds intentionally dead-ended un-set-up servers
 * ("complete setup on a phone first"). That restriction is lifted — a TV can
 * now bootstrap a fresh server and join via invite, matching the phone.
 */
class TvServerSetupViewModel(
    private val authRepository: AuthRepository,
    private val cleartextConsentStore: CleartextConsentStore,
    private val getSetupStatus: suspend (String) -> ApiResult<SetupStatusResponse> = {
        authRepository.getSetupStatus(it)
    },
    private val getSignupStatus: suspend (String) -> ApiResult<SignupStatusResponse> = {
        authRepository.getSignupStatus(it)
    },
    /** v2 contract probe for a candidate; null when no probe is wired in. */
    private val probeContract: suspend (String) -> ApiV2ProbeResult? = {
        authRepository.probeServerContract(it)
    },
    /** Whether the now-active server already has a signed-in session. */
    private val hasSession: suspend () -> Boolean = { false },
    /** The HTTPS address a plain-HTTP one redirects to, if any ([SecureOriginResolver.secureOrigin]). */
    private val secureOrigin: suspend (String) -> String? = { null },
    private val candidateUrls: (TvServerSetupUiState) -> List<String> = {
        buildServerSetupCandidateUrls(it.serverUrl, it.selectedScheme, it.port)
    },
) : ViewModel() {

    private val _uiState = MutableStateFlow(TvServerSetupUiState())
    val uiState: StateFlow<TvServerSetupUiState> = _uiState.asStateFlow()
    private var pendingCleartextConnection: PendingTvCleartextConnection? = null
    private var connectJob: Job? = null

    init {
        viewModelScope.launch {
            val saved = authRepository.getServerUrl()
            // Skip the shared TokenManager's `http://localhost:8090` placeholder
            // default — a TV device can't reach its own localhost, and showing
            // that URL forces every user to delete it before typing their real
            // server. The placeholder prop on the TextField gives better UX.
            if (saved.isNotBlank() && saved != LOCALHOST_PLACEHOLDER) {
                _uiState.update { it.copy(serverUrl = saved) }
            }
        }
    }

    private companion object {
        private const val LOCALHOST_PLACEHOLDER = "http://localhost:8090"
    }

    fun onServerUrlChanged(url: String) {
        _uiState.update { it.copy(serverUrl = url, error = null, discoveryError = null) }
    }

    fun onSchemeSelected(scheme: ServerSetupScheme) {
        _uiState.update { it.copy(selectedScheme = scheme, error = null) }
    }

    fun onPortChanged(port: String) {
        _uiState.update { it.copy(port = port, error = null) }
    }

    fun onToggleAdvancedOptions() {
        _uiState.update { it.copy(showsAdvancedOptions = !it.showsAdvancedOptions) }
    }

    fun onConnectClick() {
        if (_uiState.value.isLoading) return
        val current = _uiState.value
        val candidates = try {
            candidateUrls(current)
        } catch (error: ServerSetupValidationException) {
            // The address parser's own wording (common/network).
            _uiState.update { it.copy(error = error.message?.let(UiText::Raw)) }
            return
        }
        connect(candidates, found = null)
    }

    /**
     * Connects to a server found on the local network exactly as if its
     * address had been typed: the same probes, and the same plain-HTTP
     * consent before anything is saved. Repeat presses while connecting are
     * ignored, since the row stays focusable.
     */
    fun connectTo(server: DiscoveredServer) {
        if (_uiState.value.isLoading) return
        connect(listOf(server.url), found = server)
    }

    private fun connect(candidates: List<String>, found: DiscoveredServer?) {
        connectJob = viewModelScope.launch {
            pendingCleartextConnection = null
            _uiState.update {
                it.copy(
                    isLoading = true,
                    error = null,
                    discoveryError = null,
                    pendingCleartextUrl = null,
                    connectingServerUrl = found?.url,
                )
            }

            val answered = probe(candidates)
            // Reads follow a proxy's redirect to HTTPS, but sign-in stops at
            // it: the address the redirect leads to is the one to save, so it
            // is probed itself.
            val secure = (answered as? TvServerSetupProbeResult.Success)?.let { secureOrigin(it.serverUrl) }
            when (val result = if (secure == null) answered else probe(listOf(secure))) {
                is TvServerSetupProbeResult.Success -> {
                    handleSuccessfulConnection(result.serverUrl, result.destination, result.contract)
                }
                is TvServerSetupProbeResult.Failure -> {
                    _uiState.update {
                        if (found == null) {
                            // The typed address stays as typed: a tried URL
                            // carries its port, which would override the Port field.
                            it.copy(
                                isLoading = false,
                                error = result.message,
                            )
                        } else {
                            it.copy(
                                isLoading = false,
                                discoveryError = result.message,
                            )
                        }
                    }
                }
            }
        }.apply {
            invokeOnCompletion { cause ->
                if (cause is CancellationException) _uiState.update { it.copy(isLoading = false) }
            }
        }
    }

    /**
     * Stops the running attempt without an error; what was typed stays. The
     * screen keeps its connecting state until the attempt has ended. Not
     * offered once the server is being saved: the app goes on to it.
     */
    fun cancelConnect() {
        connectJob?.cancel()
    }

    fun confirmCleartextConnection() {
        if (_uiState.value.isLoading) return
        val pending = pendingCleartextConnection ?: return
        _uiState.update { it.copy(isLoading = true, error = null) }
        viewModelScope.launch {
            cleartextConsentStore.approve(pending.origin)
            if (pendingCleartextConnection !== pending) return@launch
            pendingCleartextConnection = null
            persistAndNavigate(pending.serverUrl, pending.destination, pending.contract)
        }
    }

    fun cancelCleartextConnection() {
        pendingCleartextConnection = null
        _uiState.update {
            it.copy(pendingCleartextUrl = null, isLoading = false)
        }
    }

    fun onNavigationConsumed() {
        _uiState.update { it.copy(navigateTo = null) }
    }

    private suspend fun probe(candidates: List<String>) = probeTvServerSetupCandidates(
        candidates = candidates,
        getSetupStatus = getSetupStatus,
        getSignupStatus = getSignupStatus,
        probeContract = probeContract,
    )

    private suspend fun handleSuccessfulConnection(
        serverUrl: String,
        destination: TvServerSetupDestination,
        contract: ServerContract?,
    ) {
        if (serverUrl.startsWith("http://", ignoreCase = true)) {
            val origin = cleartextOrigin(serverUrl)
            if (origin == null) {
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        error = UiText.Res(CommonR.string.setup_error_cleartextIdentity),
                        pendingCleartextUrl = null,
                        navigateTo = null,
                    )
                }
                return
            }
            if (cleartextConsentStore.isApproved(origin)) {
                persistAndNavigate(serverUrl, destination, contract)
                return
            }
            pendingCleartextConnection = PendingTvCleartextConnection(
                serverUrl = serverUrl,
                origin = origin,
                destination = destination,
                contract = contract,
            )
            _uiState.update {
                it.copy(
                    isLoading = false,
                    pendingCleartextUrl = origin,
                    navigateTo = null,
                )
            }
            return
        }
        persistAndNavigate(serverUrl, destination, contract)
    }

    private suspend fun persistAndNavigate(
        serverUrl: String,
        destination: TvServerSetupDestination,
        contract: ServerContract?,
    ) {
        currentCoroutineContext().ensureActive()
        _uiState.update { it.copy(isSaving = true) }
        // Stopping partway would leave the server saved but not active.
        withContext(NonCancellable) { saveAndNavigate(serverUrl, destination, contract) }
    }

    private suspend fun saveAndNavigate(
        serverUrl: String,
        destination: TvServerSetupDestination,
        contract: ServerContract?,
    ) {
        authRepository.setServerUrl(serverUrl, contract)
        // A saved server that is still signed in goes straight to its
        // profiles; only a server without a session needs sign-in.
        val next = if (destination is TvServerSetupDestination.Login && hasSession()) {
            TvServerSetupDestination.Profiles
        } else {
            destination
        }
        _uiState.update {
            it.copy(
                serverUrl = serverUrl,
                isLoading = false,
                isSaving = false,
                pendingCleartextUrl = null,
                navigateTo = next,
            )
        }
    }
}

private data class PendingTvCleartextConnection(
    val serverUrl: String,
    val origin: String,
    val destination: TvServerSetupDestination,
    val contract: ServerContract?,
)

internal suspend fun probeTvServerSetupCandidates(
    candidates: List<String>,
    getSetupStatus: suspend (String) -> ApiResult<SetupStatusResponse>,
    getSignupStatus: suspend (String) -> ApiResult<SignupStatusResponse>,
    probeContract: suspend (String) -> ApiV2ProbeResult? = { null },
): TvServerSetupProbeResult {
    for ((index, candidate) in candidates.withIndex()) {
        val isLastCandidate = index == candidates.lastIndex

        // One contract probe per established connection: a v1-only server is
        // the explicit update-server state, never a v1 retry, and Silo's
        // Jellyfin compatibility listener tells the viewer to use the main
        // Silo server address instead.
        val probe = probeContract(candidate)
        if (probe is ApiV2ProbeResult.JellyfinCompatEndpoint) {
            return TvServerSetupProbeResult.Failure(
                message = UiText.Res(CommonR.string.setup_error_jellyfinCompat),
            )
        }
        if (probe is ApiV2ProbeResult.UpdateServer) {
            return TvServerSetupProbeResult.Failure(
                message = ServerContract.UPDATE_REQUIRED_TEXT,
            )
        }
        // Anything else the probe said (V2, a transient failure, or a timeout)
        // is superseded by the v2 setup call succeeding below, which is proof
        // of v2 on its own; a Failure must not be handed on as UNKNOWN, or a
        // stale UPDATE_REQUIRED would survive.
        val contract = CONTRACT_PROVEN_BY_V2_RESPONSE

        when (val result = getSetupStatus(candidate)) {
            is ApiResult.Success -> {
                if (result.data.needsSetup) {
                    return TvServerSetupProbeResult.Success(
                        serverUrl = candidate,
                        destination = TvServerSetupDestination.Setup,
                        contract = contract,
                    )
                }
            }
            is ApiResult.Error -> {
                if (result.error == ApiV2Probe.JELLYFIN_COMPAT_ENDPOINT_PROBLEM) {
                    return TvServerSetupProbeResult.Failure(
                        message = UiText.Res(CommonR.string.setup_error_jellyfinCompat),
                    )
                }
                if (!isLastCandidate) continue
                // A bare HTTP error (a 404 from something that isn't Silo)
                // carries no message; fall back to Apple TV's wording.
                return TvServerSetupProbeResult.Failure(
                    message = result.message.takeIf { it.isNotBlank() }
                        ?.let { UiText.Res(CommonR.string.tvSignIn_server_unreachableWithReason, listOf(it)) }
                        ?: NETWORK_ERROR_MESSAGE,
                )
            }
            is ApiResult.NetworkError -> {
                if (!isLastCandidate) continue
                return TvServerSetupProbeResult.Failure(
                    message = NETWORK_ERROR_MESSAGE,
                )
            }
        }

        val signupEnabled = when (val signupResult = getSignupStatus(candidate)) {
            is ApiResult.Success -> signupResult.data.enabled
            else -> false
        }
        return TvServerSetupProbeResult.Success(
            serverUrl = candidate,
            destination = TvServerSetupDestination.Login(signupEnabled = signupEnabled),
            contract = contract,
        )
    }

    return TvServerSetupProbeResult.Failure(
        message = NETWORK_ERROR_MESSAGE,
    )
}

private val NETWORK_ERROR_MESSAGE = UiText.Res(CommonR.string.setup_error_unreachable)
