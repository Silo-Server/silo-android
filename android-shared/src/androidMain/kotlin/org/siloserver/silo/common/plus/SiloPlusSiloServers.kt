package org.siloserver.silo.common.plus

import android.app.Activity
import android.content.Intent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.koin.java.KoinJavaComponent
import org.siloserver.silo.model.server.AccountEntry
import org.siloserver.silo.model.server.ServerEntry
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.network.accountsOn

/**
 * Silo+ "Silo servers": every saved Silo server in the Media Servers hub, next
 * to Emby, Jellyfin and Plex. The hub can't switch servers itself, so it
 * leaves a [Request] here and brings the app back; the phone and TV
 * navigation pick it up and run the app's own account switch (Change
 * Account), so sign-in, profile pickers and PINs behave as they always do.
 */
object SiloPlusSiloServers {

    sealed interface Request {
        /** Open this saved server: its most recently used account, or sign-in when it has none. */
        data class SwitchTo(val serverId: String) : Request

        /** Add another Silo server (the server-address screen). */
        data object AddServer : Request
    }

    /** One saved Silo server as the hub shows it. */
    data class Row(
        val server: ServerEntry,
        val account: AccountEntry?,
        val isActive: Boolean,
    ) {
        val name: String get() = server.displayName
        val status: String
            get() {
                val who = account?.username?.takeIf { it.isNotBlank() }
                return when {
                    isActive && who != null -> "In use · signed in as $who"
                    isActive -> "In use"
                    account == null -> "Not signed in"
                    account.needsSignIn -> "Sign in again${who?.let { " as $it" }.orEmpty()}"
                    who != null -> "Signed in as $who"
                    else -> "Signed in"
                }
            }
    }

    private val _pending = MutableStateFlow<Request?>(null)

    /** A switch or add the hub asked for, waiting for the app's navigation. */
    val pending: StateFlow<Request?> = _pending.asStateFlow()

    /** Takes [pending], so it runs once. */
    fun take(): Request? = _pending.value.also { _pending.value = null }

    /** Takes [pending] only when it is a switch, for the Change Account screen. */
    fun takeSwitch(): String? {
        val r = _pending.value as? Request.SwitchTo ?: return null
        _pending.value = null
        return r.serverId
    }

    private fun registry(): ServerRegistry? =
        runCatching { KoinJavaComponent.get<ServerRegistry>(ServerRegistry::class.java) }.getOrNull()

    /** Saved Silo servers, the one in use first, then by last use. */
    fun rows(): List<Row> {
        val reg = registry() ?: return emptyList()
        val active = reg.activeServerId.value
        return reg.entries.value
            .sortedWith(compareByDescending<ServerEntry> { it.id == active }.thenByDescending { it.lastUsedAtEpochMs })
            .map { s ->
                val account = if (s.id == active) reg.activeAccount.value ?: reg.accountsOn(s.id).firstOrNull()
                else reg.accountsOn(s.id).firstOrNull()
                Row(s, account, s.id == active)
            }
    }

    /**
     * Opens a saved server from the hub. The one in use, already signed in,
     * just returns to Silo; any other is switched to by the app.
     */
    fun open(activity: Activity, row: Row) {
        val signedInHere = row.isActive && row.account != null && !row.account.needsSignIn
        if (!signedInHere) _pending.value = Request.SwitchTo(row.server.id)
        bringAppForward(activity)
    }

    /** "Add a Silo server". */
    fun add(activity: Activity) {
        _pending.value = Request.AddServer
        bringAppForward(activity)
    }

    /** Back to the app's main screen, closing the hub above it. */
    private fun bringAppForward(activity: Activity) {
        val launch = activity.packageManager.getLaunchIntentForPackage(activity.packageName)
            ?: activity.packageManager.getLeanbackLaunchIntentForPackage(activity.packageName)
            ?: return
        val component = launch.component ?: return
        activity.startActivity(
            Intent().setComponent(component)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        activity.finish()
    }
}
