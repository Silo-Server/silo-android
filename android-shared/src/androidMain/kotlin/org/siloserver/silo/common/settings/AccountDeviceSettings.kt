package org.siloserver.silo.common.settings

import android.content.SharedPreferences
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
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

    /** [key]'s value, or [default], and each change after. */
    fun stringFlow(prefs: SharedPreferences, key: String, default: String): Flow<String> = callbackFlow {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { changed, changedKey ->
            if (changedKey == key || changedKey == null) trySend(changed.getString(key, null) ?: default)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        send(prefs.getString(key, null) ?: default)
        awaitClose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }.distinctUntilChanged()
}
