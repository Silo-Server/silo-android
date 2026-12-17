package org.siloserver.silo.common.player

import androidx.annotation.StringRes
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withTimeoutOrNull
import org.siloserver.silo.common.R
import org.siloserver.silo.common.direct.DirectState
import org.siloserver.silo.common.settings.DIRECT_DEVICE_LIMIT
import org.siloserver.silo.common.settings.PlayerSettingsStore
import org.siloserver.silo.common.settings.setConnectionPath
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.repository.DIRECT_UNAVAILABLE_ERROR

/**
 * The Direct-unavailable stop (Silo rule 5), the same on phone and TV: a
 * Direct-only device whose start, replan or seek ends in `direct_unavailable`,
 * or whose session the bundle's `stop_direct_only` action stops, shows why and
 * offers a one-tap switch to Automatic that plays on where it stopped.
 */

/** Whether [result] is the session manager's `direct_unavailable` answer. */
fun ApiResult<*>.isDirectUnavailable(): Boolean = (this as? ApiResult.Error)?.error == DIRECT_UNAVAILABLE_ERROR

/**
 * The stop's message: the device limit when the server refused this device's
 * last enrollment for it, else that a direct connection is unavailable.
 */
@StringRes
fun directUnavailableMessageRes(direct: DirectState?): Int =
    if (direct?.enrollRefusal == DIRECT_DEVICE_LIMIT) R.string.error_direct_device_limit else R.string.player_error_directUnavailable

/**
 * Where Switch to Automatic plays from, recorded when the stop is shown: for
 * a session that was playing, the player's position at the stop
 * ([stoppedAt], on the source timeline); for a start that was refused, null
 * there, and the position that start asked for ([requested]). Never the
 * screen's clock after a refused start, which still holds what played before
 * it (the episode Next Up left at its end).
 */
fun directStopRestartPosition(stoppedAt: Double?, requested: Double?): Double? =
    stoppedAt?.takeIf { it > 0.0 } ?: requested

/** How a load that failed is shown. */
enum class LoadFailureShown {
    /** The Direct-unavailable stop, with Switch to Automatic: nothing plays. */
    DIRECT_STOP,

    /** The playing version stays, and a notice says the replacement failed (the stop's text for `direct_unavailable`). */
    REPLACEMENT_NOTICE,

    /** The ordinary error screen. */
    ERROR,
}

/**
 * The rule for a failed load, the same on phone and TV: one that replaced a
 * version still playing ([keepsCurrent]) keeps it, whatever the failure;
 * the full stop is for a `direct_unavailable` load with nothing to keep.
 */
fun loadFailureShown(directUnavailable: Boolean, keepsCurrent: Boolean): LoadFailureShown = when {
    keepsCurrent -> LoadFailureShown.REPLACEMENT_NOTICE
    directUnavailable -> LoadFailureShown.DIRECT_STOP
    else -> LoadFailureShown.ERROR
}

/**
 * Switch to Automatic's single flight, the same on phone and TV: while one
 * switch runs (its write, its wait of up to [SWITCH_TO_AUTOMATIC_WAIT_MS] and
 * the restart's start), a further tap is ignored.
 */
class SwitchToAutomaticGate {
    private val pending = java.util.concurrent.atomic.AtomicBoolean(false)

    /** True when this tap starts a switch; false while one runs. */
    fun tryBegin(): Boolean = pending.compareAndSet(false, true)

    fun end() = pending.set(false)
}

/**
 * The stop's message resource while it is shown, following [states]: the
 * device limit as soon as the server refuses this device's enrollment for it.
 */
fun directUnavailableMessages(states: Flow<DirectState?>): Flow<Int> =
    states.map(::directUnavailableMessageRes).distinctUntilChanged()

/**
 * Switch to Automatic: stores `automatic` for the account [accountIds] names
 * now, then waits (at most [waitMs]) until Silo Direct has taken it, so the
 * start that follows is not refused again on the old value. False with no
 * active account, when nothing changed and the caller restarts nothing.
 */
suspend fun switchConnectionPathToAutomatic(
    store: PlayerSettingsStore,
    accountIds: Flow<String?>,
    directStates: Flow<DirectState?>,
    waitMs: Long = SWITCH_TO_AUTOMATIC_WAIT_MS,
): Boolean {
    if (!setConnectionPath(store, accountIds, directOnly = false)) return false
    withTimeoutOrNull(waitMs) { directStates.first { it == null || !it.directOnly } }
    return true
}

/** How long Switch to Automatic waits for Silo Direct before it plays all the same. */
const val SWITCH_TO_AUTOMATIC_WAIT_MS = 2_000L
