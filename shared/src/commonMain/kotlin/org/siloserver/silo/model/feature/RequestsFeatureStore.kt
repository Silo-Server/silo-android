package org.siloserver.silo.model.feature

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.repository.RequestsRepository

/**
 * Server-gated media requests capability.
 *
 * Matches the Apple clients: entry points start hidden, a successful
 * `/api/v2/requests/status` probe controls visibility, transient failures keep
 * the previous value, and reset hides the surface before a server/profile switch
 * can reuse stale capability state. Reset also clears [RequestsRepository]'s
 * session state, since both shells call it on sign-in, sign-out, and every
 * server or profile switch. The feature counts only when the server
 * says this profile is `allowed` and the state is `available`.
 *
 * With a [scope], a requests call the server refuses as requests-off
 * ([RequestsRepository.capabilityRefusals]) probes again, so an app that stays
 * in the foreground still sees the change.
 *
 * Request administration (approve, decline, retry, limits) stays in web admin:
 * the native clients never probe or expose it.
 */
class RequestsFeatureStore(
    private val repository: RequestsRepository,
    scope: CoroutineScope? = null,
) {
    private val _access = MutableStateFlow(RequestsAccess.Unknown)
    /**
     * Whether this profile can use requests, as one value: a collector never
     * sees half of a change. [isEnabled], [isKnownUnavailable] and
     * [isSwitchedOff] follow it.
     */
    val access: StateFlow<RequestsAccess> = _access.asStateFlow()

    private val _isEnabled = MutableStateFlow(false)
    val isEnabled: StateFlow<Boolean> = _isEnabled.asStateFlow()

    private val _isResolved = MutableStateFlow(false)
    /** A probe has answered (or failed) since the last [reset]; until then [isEnabled] is only a default. */
    val isResolved: StateFlow<Boolean> = _isResolved.asStateFlow()

    private val _isKnownUnavailable = MutableStateFlow(false)
    /**
     * The server answered, since the last [reset], that requests are not
     * available to this profile. Open Requests screens close on this, never on
     * the default before the first answer or on a failed probe.
     */
    val isKnownUnavailable: StateFlow<Boolean> = _isKnownUnavailable.asStateFlow()

    private val _isSwitchedOff = MutableStateFlow(false)
    /**
     * The server answered, since the last [reset], that requests are turned
     * off server-wide (`requests_enabled: false`), not just for this profile.
     */
    val isSwitchedOff: StateFlow<Boolean> = _isSwitchedOff.asStateFlow()

    private val _followSupported = MutableStateFlow(false)
    /** The server lets a viewer follow a title someone else requested (`follow_supported`). */
    val followSupported: StateFlow<Boolean> = _followSupported.asStateFlow()

    private val _removeFailedSupported = MutableStateFlow(false)
    /** The server lets a viewer remove their own failed request (`remove_failed_supported`). */
    val removeFailedSupported: StateFlow<Boolean> = _removeFailedSupported.asStateFlow()

    private val _missingSeasonsRequestable = MutableStateFlow(false)
    /** A series in the library can be requested for its missing seasons (`missing_seasons_requestable`). */
    val missingSeasonsRequestable: StateFlow<Boolean> = _missingSeasonsRequestable.asStateFlow()

    // Written on the UI dispatcher (reset) and read after IO resumption
    // (refresh); Volatile gives the stale-response guard a happens-before.
    @kotlin.concurrent.Volatile
    private var generation: Int = 0

    // Probes are numbered as they start, and an answer counts only if no newer
    // probe has answered yet: an older "available" can't undo a newer
    // "disabled", and a newer probe that fails doesn't discard an older answer.
    private val probeOrder = Mutex()
    private var probesStarted = 0
    private var newestAnswer = 0

    init {
        scope?.launch {
            repository.capabilityRefusals.collect {
                // Probe even while the shell's own probe is out: it may have
                // read the status before requests were turned off, and the
                // newer probe's answer wins.
                try {
                    refresh()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // A failed probe keeps the previous answer; the next refusal or foreground retries.
                }
            }
        }
    }

    /** Reads the status; true when the server answered for this session. */
    suspend fun refresh(): Boolean {
        val refreshGeneration = generation
        val ordinal = probeOrder.withLock { ++probesStarted }
        val status = repository.status()
        probeOrder.withLock {
            if (refreshGeneration != generation) return false
            if (status !is ApiResult.Success) {
                // A transient failure shouldn't yank an already-visible entry point.
                _isResolved.value = true
                return false
            }
            // A newer probe has answered already; its answer stands.
            if (ordinal <= newestAnswer) return true
            newestAnswer = ordinal
            val enabled = status.data.isAvailable
            // Follow and remove support first, so nothing that watches isEnabled reads a stale value of them.
            _followSupported.value = enabled && status.data.followSupported
            _removeFailedSupported.value = enabled && status.data.removeFailedSupported
            _missingSeasonsRequestable.value = enabled && status.data.missingSeasonsRequestable
            publish(
                when {
                    enabled -> RequestsAccess.On
                    !status.data.requestsEnabled -> RequestsAccess.SwitchedOff
                    else -> RequestsAccess.Denied
                },
            )
            _isResolved.value = true
        }
        return true
    }

    /**
     * Re-probe when the app returns to the foreground, so an admin turning
     * requests off (or on) while the app was in the background shows up
     * without a restart, as on Apple. The caller checks that someone is signed
     * in. It doesn't wait for the shell's own probe: a phone restored onto a
     * Requests screen never shows the tab screen that starts that probe, and a
     * shell probe still out may have read the status before requests were
     * turned off. The newer answer wins, and an answer from before a server or
     * profile switch is discarded.
     */
    suspend fun refreshAfterReturnToForeground() {
        val before = _access.value
        val answered = refresh()
        // A changed status already sets off its own checks; a failed read tells nothing new.
        if (answered && _access.value == before) _foregroundReturns.tryEmit(Unit)
    }

    private val _foregroundReturns = MutableSharedFlow<Unit>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    /**
     * Emits when a [refreshAfterReturnToForeground] gets the server's answer
     * and the status is unchanged, so other access checks can run again: a
     * change made while the app was away (a profile blocked while the server
     * switch stays off) may leave the status the same. A changed status sets
     * off its own checks, and a failed or cancelled refresh emits nothing.
     */
    val foregroundReturns: SharedFlow<Unit> = _foregroundReturns.asSharedFlow()

    /** Sets [access], then the flows that follow it. */
    private fun publish(access: RequestsAccess) {
        _access.value = access
        _isSwitchedOff.value = access == RequestsAccess.SwitchedOff
        _isEnabled.value = access == RequestsAccess.On
        _isKnownUnavailable.value = access == RequestsAccess.SwitchedOff || access == RequestsAccess.Denied
    }

    fun reset() {
        generation += 1
        repository.reset()
        publish(RequestsAccess.Unknown)
        _followSupported.value = false
        _removeFailedSupported.value = false
        _missingSeasonsRequestable.value = false
        _isResolved.value = false
    }
}

/** Whether this profile can use requests, from the last `/api/v2/requests/status` answer. */
enum class RequestsAccess {
    /** No probe has answered since the last reset. */
    Unknown,
    On,
    /** Requests are turned off server-wide (`requests_enabled: false`). */
    SwitchedOff,
    /** Requests are on for the server, but not for this profile. */
    Denied,
}
