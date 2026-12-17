package org.siloserver.silo.common.player

import androidx.annotation.StringRes
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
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
 * Where Switch to Automatic plays from: where the stopped session had got to
 * ([playedSeconds], on the source timeline), or the position the failed load
 * asked for ([requested]) when nothing had played.
 */
fun directStopRestartPosition(playedSeconds: Double, requested: Double?): Double? =
    playedSeconds.takeIf { it > 0.0 } ?: requested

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
