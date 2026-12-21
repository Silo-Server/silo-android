package org.siloserver.silo.common.settings

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import org.siloserver.silo.network.ServerRegistry

/** The enrollment refusal that Settings and the Direct-unavailable stop show: the account has its most devices on Direct. */
const val DIRECT_DEVICE_LIMIT = "direct_device_limit"

/**
 * Sets the connection path of the account [accountIds] names now, for as long
 * as the app runs ([PlayerSettingsStore.setConnectionPath]). False with no
 * active account. The Direct-unavailable stop's Switch to Automatic uses it;
 * no settings screen offers the choice.
 */
suspend fun setConnectionPath(store: PlayerSettingsStore, accountIds: Flow<String?>, directOnly: Boolean): Boolean {
    val accountId = accountIds.first() ?: return false
    store.setConnectionPath(accountId, if (directOnly) CONNECTION_PATH_DIRECT_ONLY else CONNECTION_PATH_AUTOMATIC)
    return true
}

/** The registry's active saved account, as the store keys it. */
fun ServerRegistry.activeAccountIds(): Flow<String?> =
    activeAccount.map { it?.localAccountId }
