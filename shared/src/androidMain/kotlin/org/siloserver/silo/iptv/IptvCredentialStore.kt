package org.siloserver.silo.iptv

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/**
 * Encrypted credential storage for IPTV accounts.
 *
 * Uses a dedicated file (`silo_iptv_credentials`) completely separate from
 * Silo Server's `silo_secure_tokens` file.
 */
interface IptvCredentialStore {
    fun getPassword(accountId: String): String?
    fun setPassword(accountId: String, password: String)
    fun removePassword(accountId: String)
}

class AndroidIptvCredentialStore(context: Context) : IptvCredentialStore {
    private val prefs: SharedPreferences by lazy {
        val appContext = context.applicationContext
        runCatching {
            @Suppress("DEPRECATION")
            val masterKey = MasterKey.Builder(appContext)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            @Suppress("DEPRECATION")
            EncryptedSharedPreferences.create(
                appContext,
                PREFS_NAME,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
            )
        }.getOrElse {
            // Fallback on broken Keystore implementations (rare low-cost Android TV boxes)
            appContext.getSharedPreferences(FALLBACK_PREFS_NAME, Context.MODE_PRIVATE)
        }
    }

    override fun getPassword(accountId: String): String? =
        prefs.getString(keyFor(accountId), null)

    override fun setPassword(accountId: String, password: String) {
        prefs.edit().putString(keyFor(accountId), password).apply()
    }

    override fun removePassword(accountId: String) {
        prefs.edit().remove(keyFor(accountId)).apply()
    }

    private fun keyFor(accountId: String) = "pw_$accountId"

    companion object {
        private const val PREFS_NAME = "silo_iptv_credentials"
        private const val FALLBACK_PREFS_NAME = "silo_iptv_credentials_fallback"
    }
}

class InMemoryIptvCredentialStore : IptvCredentialStore {
    private val map = LinkedHashMap<String, String>()
    override fun getPassword(accountId: String): String? = map[accountId]
    override fun setPassword(accountId: String, password: String) {
        map[accountId] = password
    }
    override fun removePassword(accountId: String) {
        map.remove(accountId)
    }
}
