package org.siloserver.silo.android.ui.screens.home

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import org.siloserver.silo.common.store.AccountScopedKeys
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.repository.LegacyHomeLayout
import org.siloserver.silo.repository.LegacyHomeLayoutStore

internal class LegacyPhoneHomeLayout(context: Context) : LegacyHomeLayoutStore {
    private val preferences = context.getSharedPreferences("home_section_preferences", Context.MODE_PRIVATE)

    private fun key(owner: AuthScopeSnapshot): String {
        val account = owner.accountId?.let { AccountScopedKeys.token(it) + "." }.orEmpty()
        return "android.homeSections.v1.${owner.serverId}.$account${owner.profileId}"
    }

    override suspend fun read(owner: AuthScopeSnapshot): LegacyHomeLayout? = withContext(Dispatchers.IO) {
        val raw = preferences.getString(key(owner), null) ?: return@withContext null
        try {
            Json.decodeFromString<LegacyHomeLayout>(raw)
        } catch (_: SerializationException) {
            null
        }
    }

    override suspend fun retire(owner: AuthScopeSnapshot) {
        preferences.edit().remove(key(owner)).apply()
    }
}
