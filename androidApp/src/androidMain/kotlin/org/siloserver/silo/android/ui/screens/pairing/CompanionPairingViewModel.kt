package org.siloserver.silo.android.ui.screens.pairing

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.siloserver.silo.android.ui.screens.pin.PhonePinCheck
import org.siloserver.silo.android.ui.screens.pin.PhonePinController
import org.siloserver.silo.android.ui.screens.pin.PhonePinOffer
import org.siloserver.silo.android.ui.screens.pin.PhonePinRequests
import org.siloserver.silo.common.pairing.CompanionAccountChoice
import org.siloserver.silo.common.pairing.CompanionPairingAccount
import org.siloserver.silo.common.pairing.CompanionPairingApproval
import org.siloserver.silo.common.pairing.CompanionPairingCoordinator
import org.siloserver.silo.common.pairing.CompanionPairingNsdBrowser
import org.siloserver.silo.common.pairing.CompanionPairingResult
import org.siloserver.silo.common.pairing.CompanionPairingServer
import org.siloserver.silo.common.pairing.CompanionPairingServerStore
import org.siloserver.silo.common.pairing.CompanionPairingStatus
import org.siloserver.silo.common.pairing.CompanionPairingTarget

/**
 * A nearby TV this phone can help. [signInServer] is set for a signed-out
 * TV (`st=login`): the one saved server whose verified identity matches the
 * TV's `srv`, pushed without a chooser, as one of its accounts.
 */
data class CompanionOffer(
    val target: CompanionPairingTarget,
    val signInServer: CompanionPairingServer? = null,
    /** Set for a TV asking for a profile's PIN (`st=pin`), as the server describes it. */
    val pin: PhonePinOffer? = null,
) {
    /** The accounts the sign-in card offers: a choice only when there are two or more. */
    val signInAccounts: List<CompanionPairingAccount>
        get() = signInServer?.approvableAccounts.orEmpty()

    /** The sign-in card's starting choice: the account in use on that server. */
    val defaultSignInAccountId: String?
        get() = (signInAccounts.firstOrNull { it.isCurrent } ?: signInAccounts.firstOrNull())?.id
}

/**
 * The app-wide nearby-TV offer. Only TVs this phone can actually serve are
 * offered: first-run (`st=setup`, or no `st` from older TVs) when the phone
 * has a signed-in server, and signed-out (`st=login`) TVs only when the phone
 * holds the server they advertise. A TV asking for a PIN (`st=pin`) is
 * offered while the server says one of this phone's accounts may answer it.
 * Closing the card hides one TV advertising session; a new session is offered
 * again.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CompanionPairingViewModel(
    private val browser: CompanionPairingNsdBrowser,
    private val coordinator: CompanionPairingCoordinator,
    private val serverStore: CompanionPairingServerStore,
    private val pinRequests: PhonePinRequests,
    private val phonePin: PhonePinController,
    nearby: Flow<List<CompanionPairingTarget>> = browser.targets,
) : ViewModel() {
    /** PIN requests the server says aren't this phone's, or are over. */
    private val refusedPins = mutableSetOf<String>()
    private var shown = emptyList<CompanionOffer>()
    private val dismissed = MutableStateFlow<Set<String>>(emptySet())

    val offers: StateFlow<List<CompanionOffer>> = combine(nearby, dismissed) { targets, hidden ->
        targets.filter { (it.isOfferable || it.isPinTv) && it.dismissalKey !in hidden }
    }.transformLatest { targets ->
        var servers = if (targets.isEmpty()) emptyList() else signedInServers()
        if (servers.isEmpty()) {
            shown = emptyList()
            emit(shown)
            return@transformLatest
        }
        // A card goes with its TV at once: the lookups below can take long.
        // The others stay up meanwhile, so none blinks when another TV changes.
        shown = shown.filter { card -> targets.any { it.dismissalKey == card.target.dismissalKey } }
        emit(shown)
        val (pinTvs, setupTvs) = targets.partition { it.isPinTv }
        val setups = setupTvs.mapNotNull { target ->
            if (target.isSignedOutTv) {
                coordinator.serverForSignedOutTv(target)?.let { CompanionOffer(target, it) }
            } else {
                CompanionOffer(target)
            }
        }
        val kept = shown.filter { it.pin != null }
        shown = kept + setups
        emit(shown)
        while (true) {
            val waiting = pinTvs.filter { it.requestId !in refusedPins }
            val checked = waiting.mapNotNull { target ->
                val card = shown.firstOrNull { it.target.dismissalKey == target.dismissalKey }?.pin
                when (val check = if (card != null) pinRequests.checkAgain(card) else pinRequests.check(target, servers)) {
                    is PhonePinCheck.Offer -> CompanionOffer(target, pin = check.offer)
                    PhonePinCheck.Refused -> null.also { target.requestId?.let(refusedPins::add) }
                    PhonePinCheck.Unknown -> null
                }
            }
            shown = checked + setups
            emit(shown)
            if (waiting.isEmpty()) return@transformLatest
            // The TV may close its prompt, or another phone answer it first.
            delay(PIN_CHECK_INTERVAL_MS)
            servers = signedInServers()
        }
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = emptyList(),
    )

    private suspend fun signedInServers() = serverStore.snapshot().servers.filter { it.approvableAccounts.isNotEmpty() }

    val status: StateFlow<CompanionPairingStatus> = coordinator.status

    private val _pendingApproval = MutableStateFlow<CompanionPairingApproval?>(null)
    val pendingApproval: StateFlow<CompanionPairingApproval?> = _pendingApproval.asStateFlow()

    private val _accountChoice = MutableStateFlow<CompanionAccountChoice?>(null)
    val accountChoice: StateFlow<CompanionAccountChoice?> = _accountChoice.asStateFlow()

    private var pendingAccountSelection: CompletableDeferred<Set<String>>? = null
    private var pendingDecision: CompletableDeferred<Boolean>? = null
    private var pairingJob: Job? = null
    private var active = false

    /**
     * Discover nearby TVs only while the offer can be shown: not over the
     * sign-in chain or playback, where the host hides it, so those routes run
     * no multicast discovery or identity probes. A pairing in progress when
     * the offer is hidden (a sign-out, an expired session) is cancelled.
     */
    fun setActive(enabled: Boolean) {
        if (enabled == active) return
        active = enabled
        if (enabled) {
            // Another account may have signed in on this phone since.
            refusedPins.clear()
            pinRequests.startOver()
            browser.start()
        } else {
            dismissPairing()
            browser.stop()
        }
    }

    /** [signInAccountId]: for a signed-out TV, the account chosen on its card (null: the one in use). */
    fun pair(offer: CompanionOffer, signInAccountId: String? = offer.defaultSignInAccountId) {
        if (offer.pin != null) {
            phonePin.open { offer.pin.request }
            return
        }
        if (pairingJob?.isActive == true) return
        val target = offer.target
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            val self = kotlin.coroutines.coroutineContext[Job]
            try {
                coordinator.pair(
                    target = target,
                    signInServer = offer.signInServer,
                    signInAccountId = signInAccountId,
                    chooseAccounts = { choice ->
                        val selection = CompletableDeferred<Set<String>>()
                        pendingAccountSelection = selection
                        _accountChoice.value = choice
                        try {
                            selection.await()
                        } finally {
                            _accountChoice.value = null
                            pendingAccountSelection = null
                        }
                    },
                    confirmMatch = { approval ->
                        val decision = CompletableDeferred<Boolean>()
                        pendingDecision = decision
                        _pendingApproval.value = approval
                        try {
                            decision.await()
                        } finally {
                            _pendingApproval.value = null
                            pendingDecision = null
                        }
                    },
                ).also { result ->
                    // The TV stops advertising once it's set up; its session
                    // must not be offered again.
                    if (result is CompanionPairingResult.Completed) hide(target)
                }
            } finally {
                if (pairingJob === self) pairingJob = null
            }
        }
        pairingJob = job
        job.start()
    }

    /** Continue with the chooser rows [keys] ([org.siloserver.silo.common.pairing.CompanionPairingDestination.key]). */
    fun continueWithAccounts(keys: Set<String>) {
        val choice = _accountChoice.value ?: return
        if (choice.resolve(keys).isNotEmpty()) {
            pendingAccountSelection?.complete(keys)
        }
    }

    fun approveMatchCode() {
        pendingDecision?.complete(true)
    }

    fun cancelMatchCode() {
        pendingDecision?.complete(false)
    }

    /**
     * The person closed the card ("Not now", Cancel, Back, Close or Done):
     * hide this TV's advertising session and reset. The TV is offered again
     * on its next advertising session (a new `sid`); "Try again" on a failure
     * re-offers it explicitly.
     */
    fun dismiss(target: CompanionPairingTarget) {
        hide(target)
        dismissPairing()
    }

    fun dismissPairing() {
        val finished = coordinator.status.value is CompanionPairingStatus.Completed
        pendingAccountSelection?.cancel()
        pendingAccountSelection = null
        _accountChoice.value = null
        pendingDecision?.cancel()
        pendingDecision = null
        _pendingApproval.value = null
        pairingJob?.cancel()
        pairingJob = null
        coordinator.reset()
        if (finished && active) {
            // Discovery restarts after a setup so the next TV (or this one,
            // signed out later) is found fresh rather than from stale results.
            browser.stop()
            browser.start()
        }
    }

    private fun hide(target: CompanionPairingTarget) {
        dismissed.update { it + target.dismissalKey }
    }

    override fun onCleared() {
        dismissPairing()
        active = false
        browser.stop()
        super.onCleared()
    }
}

private const val PIN_CHECK_INTERVAL_MS = 5_000L

/**
 * One TV advertising session: a TV that restarts advertising gets a new `sid`.
 * A PIN request is one offer however often the TV announces it.
 */
val CompanionPairingTarget.dismissalKey: String
    get() = if (isPinTv) "pin:$requestId" else "$deviceId:${sessionId ?: serviceName}"
