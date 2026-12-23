package org.siloserver.silo.common.remote

import android.content.SharedPreferences
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.SiloJson

/** What the viewer of this phone says when another device wants to play something on it. */
enum class RemoteAnswer { Always, Once, Never, Decline }

/** An answer that holds for every later request of [device]. */
@Serializable
data class RemotePermission(val device: String, val name: String, val allowed: Boolean)

/** The answers this device remembers, for each account and profile on its own. */
class RemotePermissions(private val saved: SharedPreferences? = null) {
    private val known = mutableMapOf<String, List<RemotePermission>>()

    fun of(scope: AuthScopeSnapshot): List<RemotePermission> = known.getOrPut(key(scope)) {
        saved?.getString(key(scope), null)
            ?.let { runCatching { SiloJson.decodeFromString<List<RemotePermission>>(it) }.getOrNull() }
            .orEmpty()
    }

    fun remember(scope: AuthScopeSnapshot, permission: RemotePermission) =
        save(scope, of(scope).filter { it.device != permission.device } + permission)

    fun forget(scope: AuthScopeSnapshot, device: String) = save(scope, of(scope).filter { it.device != device })

    private fun save(scope: AuthScopeSnapshot, permissions: List<RemotePermission>) {
        known[key(scope)] = permissions
        saved?.edit()?.putString(key(scope), SiloJson.encodeToString(permissions))?.apply()
    }

    private fun key(scope: AuthScopeSnapshot) = "${scope.serverId}/${scope.accountId}/${scope.profileId}"
}
