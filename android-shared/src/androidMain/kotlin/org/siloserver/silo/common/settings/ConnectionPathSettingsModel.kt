package org.siloserver.silo.common.settings

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.siloserver.silo.common.direct.DirectState

/** The enrollment refusal that [ConnectionPathUiState.deviceLimit] and the Direct-unavailable stop show. */
const val DIRECT_DEVICE_LIMIT = "direct_device_limit"

/**
 * Settings → Playback → Connection path, as both apps show it.
 * [directOnly]: the active account's stored value is `direct_only`.
 * [deviceLimit]: the server refused this device's last enrollment because the
 * account has its most devices on Direct.
 */
data class ConnectionPathUiState(
    val visible: Boolean = false,
    val directOnly: Boolean = false,
    val deviceLimit: Boolean = false,
)

/**
 * The row shows when the server offers the active account Direct, or when
 * its stored value is `direct_only`, so a viewer can always switch back.
 * [changedHere]: the viewer changed this account's value on the screen that
 * shows the row. It then stays until that screen closes: choosing Automatic
 * on a server that no longer offers Direct would otherwise take the row away
 * under the viewer, on TV with the focus on it.
 */
fun connectionPathUiState(direct: DirectState?, stored: String, changedHere: Boolean = false): ConnectionPathUiState {
    val directOnly = stored == CONNECTION_PATH_DIRECT_ONLY
    return ConnectionPathUiState(
        visible = direct?.offered == true || directOnly || changedHere,
        directOnly = directOnly,
        deviceLimit = direct?.enrollRefusal == DIRECT_DEVICE_LIMIT,
    )
}

/**
 * `playback.connection_path` of the active saved account ([accountIds], the
 * registry's `localAccountId`) on this device. A change reaches Silo Direct
 * through the store's read flow, which the coordinator follows; nothing else
 * is sent.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ConnectionPathSettingsModel(
    private val store: PlayerSettingsStore,
    private val accountIds: Flow<String?>,
    directStates: Flow<DirectState?>,
    private val scope: CoroutineScope,
) {
    /** The account whose value the viewer changed on this screen, if any. */
    private val changedAccount = MutableStateFlow<String?>(null)

    val state: StateFlow<ConnectionPathUiState> =
        combine(
            directStates,
            accountIds.flatMapLatest { id ->
                (if (id == null) flowOf(CONNECTION_PATH_AUTOMATIC) else store.connectionPathFlow(id)).map { id to it }
            },
            changedAccount,
        ) { direct, (id, stored), changed -> connectionPathUiState(direct, stored, changedHere = id != null && id == changed) }
            .stateIn(scope, SharingStarted.Eagerly, ConnectionPathUiState())

    /** Sets the active account's value; with no active account nothing is stored. */
    fun set(directOnly: Boolean) {
        scope.launch {
            // Before the write, so the row never goes away between the two.
            changedAccount.value = accountIds.first()
            setConnectionPath(store, accountIds, directOnly)
        }
    }
}

/**
 * Stores [directOnly] for the account [accountIds] names now. False with no
 * active account. The Direct-unavailable stop's Switch to Automatic uses it too.
 */
suspend fun setConnectionPath(store: PlayerSettingsStore, accountIds: Flow<String?>, directOnly: Boolean): Boolean {
    val accountId = accountIds.first() ?: return false
    store.setConnectionPath(accountId, if (directOnly) CONNECTION_PATH_DIRECT_ONLY else CONNECTION_PATH_AUTOMATIC)
    return true
}

/** The registry's active saved account, as the store keys it. */
fun org.siloserver.silo.network.ServerRegistry.activeAccountIds(): Flow<String?> =
    activeAccount.map { it?.localAccountId }
