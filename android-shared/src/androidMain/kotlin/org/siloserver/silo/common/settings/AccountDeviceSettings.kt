package org.siloserver.silo.common.settings

import org.siloserver.silo.common.store.AccountScopedKeys

/**
 * Settings of one saved account on this device, whatever its profile or
 * address: one SharedPreferences file, each key carrying the account's token,
 * so [org.siloserver.silo.common.store.AccountLocalData] drops them with the
 * account.
 */
internal object AccountDeviceSettings {
    const val PREFS_NAME = "silo_account_device_settings"

    fun key(accountId: String, setting: String): String = "${AccountScopedKeys.token(accountId)}.$setting"
}
