package org.siloserver.silo.tv.ui.screens.settings

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStoreFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.siloserver.silo.common.store.AccountScopedKeys
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.repository.LegacyHomeLayout
import org.siloserver.silo.repository.LegacyHomeLayoutStore
import java.io.IOException
import java.security.MessageDigest

internal class LegacyTvHomeLayout(private val context: Context) : LegacyHomeLayoutStore {
    // All access is serialized by the shared editor lock.
    private val stores = mutableMapOf<String, DataStore<Preferences>>()

    private fun hash(value: String) = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray()).take(8).joinToString("") { "%02x".format(it) }

    private fun store(owner: AuthScopeSnapshot): DataStore<Preferences>? {
        val name = AccountScopedKeys.profileFileName("tv_home_sections", owner.accountId, hash(owner.profileId ?: return null))
        val file = context.preferencesDataStoreFile(name)
        if (!file.exists()) return null
        return stores.getOrPut(name) { PreferenceDataStoreFactory.create(produceFile = { file }) }
    }

    private fun order(owner: AuthScopeSnapshot) = stringPreferencesKey("home_section_order_${hash(owner.serverId)}")
    private fun hidden(owner: AuthScopeSnapshot) = stringSetPreferencesKey("home_section_hidden_${hash(owner.serverId)}")

    override suspend fun read(owner: AuthScopeSnapshot): LegacyHomeLayout? = withContext(Dispatchers.IO) {
        try {
            val prefs = store(owner)?.data?.first() ?: return@withContext null
            if (order(owner) !in prefs && hidden(owner) !in prefs) return@withContext null
            LegacyHomeLayout(decode(prefs[order(owner)].orEmpty()), prefs[hidden(owner)].orEmpty())
        } catch (_: IOException) {
            null
        }
    }

    override suspend fun retire(owner: AuthScopeSnapshot) {
        withContext(Dispatchers.IO) {
            try {
                store(owner)?.edit {
                    it.remove(order(owner))
                    it.remove(hidden(owner))
                }
            } catch (_: IOException) {
                // A later attempt will see the saved server layout.
            }
        }
    }

    private fun decode(raw: String): List<String> {
        val ids = mutableListOf<String>()
        var offset = 0
        while (offset < raw.length) {
            val separator = raw.indexOf(':', offset)
            if (separator < 0) return emptyList()
            val length = raw.substring(offset, separator).toIntOrNull() ?: return emptyList()
            val start = separator + 1
            if (length !in 1..(raw.length - start)) return emptyList()
            offset = start + length
            ids += raw.substring(start, offset)
        }
        return ids
    }
}
