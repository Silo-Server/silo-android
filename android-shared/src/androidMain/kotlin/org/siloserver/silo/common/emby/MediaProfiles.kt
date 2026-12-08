package org.siloserver.silo.common.emby

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import org.siloserver.silo.common.emby.EmbyClient.Account

/**
 * Silo+ profiles for Emby, Jellyfin and Plex, as in Infuse: each person signs
 * in as their own server user (or Plex Home user), so watch history, resume
 * points, Continue watching and favourites stay theirs. One profile is active
 * per server; switching makes another the active sign-in.
 *
 * Tokens are kept encrypted with the same keystore key as the active sign-in.
 */
object MediaProfiles {

    private const val PREFS = "silo_plus_media_profiles"

    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** The people saved for [kind]'s server, the active one included once [remember] has seen it. */
    fun list(c: Context, kind: String): List<Account> {
        val raw = prefs(c).getString("list_$kind", "[]") ?: "[]"
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val token = EmbyClient.unseal(o.optString("token"))
                if (token.isEmpty()) return@mapNotNull null
                Account(o.optString("api"), o.optString("server_name"), o.optString("server_id"), o.optString("user_id"), o.optString("user_name"), token, kind)
            }
        }.getOrDefault(emptyList())
    }

    private fun write(c: Context, kind: String, list: List<Account>) {
        val arr = JSONArray()
        list.forEach {
            arr.put(
                JSONObject().put("api", it.api).put("server_name", it.serverName).put("server_id", it.serverId)
                    .put("user_id", it.userId).put("user_name", it.userName).put("token", EmbyClient.seal(it.token)),
            )
        }
        prefs(c).edit().putString("list_${kind}", arr.toString()).apply()
    }

    private fun same(a: Account, b: Account) = a.serverId == b.serverId && a.userId == b.userId && a.userName == b.userName

    /** Keeps [acc] among the saved people, replacing an older sign-in of the same person. */
    fun remember(c: Context, acc: Account) {
        val list = list(c, acc.kind).filterNot { same(it, acc) } + acc
        write(c, acc.kind, list.takeLast(MAX))
    }

    fun forget(c: Context, acc: Account) = write(c, acc.kind, list(c, acc.kind).filterNot { same(it, acc) })

    fun clear(c: Context, kind: String) {
        prefs(c).edit().remove("list_$kind").apply()
        if (kind == EmbyClient.PLEX) prefs(c).edit().remove("plex_account").apply()
    }

    /** Makes [acc] the active sign-in for its server. */
    fun switchTo(c: Context, acc: Account) {
        EmbyClient.account(c, acc.kind)?.let { remember(c, it) }
        EmbyClient.save(c, acc, EmbyClient.lastAddress(c, acc.kind).ifBlank { acc.serverName })
        remember(c, acc)
    }

    /** Ask "Who's watching?" when the server's page opens, when more than one person is saved. */
    fun askEachTime(c: Context, kind: String): Boolean = prefs(c).getBoolean("ask_$kind", false)
    fun setAskEachTime(c: Context, kind: String, ask: Boolean) = prefs(c).edit().putBoolean("ask_$kind", ask).apply()

    /** The plex.tv account token, kept for switching between Plex Home users. */
    fun plexAccountToken(c: Context): String = EmbyClient.unseal(prefs(c).getString("plex_account", "").orEmpty())
    fun setPlexAccountToken(c: Context, token: String) = prefs(c).edit().putString("plex_account", EmbyClient.seal(token)).apply()

    /** Signs in to [current]'s server as another Plex Home user and returns that profile (not yet active). */
    suspend fun plexHomeProfile(c: Context, current: Account, user: JSONObject, pin: String): Account {
        val accountToken = plexAccountToken(c).ifEmpty { throw PlexClient.PlexException("Sign out of Plex and sign in again once, so Silo+ can see your Plex Home") }
        val userToken = PlexClient.switchHomeUser(c, accountToken, user.optString("uuid"), pin)
        val server = PlexClient.servers(c, userToken).firstOrNull { it.id == current.serverId }
            ?: throw PlexClient.PlexException("${user.optString("title")} can't use ${current.serverName}")
        // Same address as now; the user's own server token.
        return Account(current.api, current.serverName, current.serverId, "plex:${user.optString("uuid")}", user.optString("title").ifBlank { user.optString("username") }, server.token, EmbyClient.PLEX)
    }

    private const val MAX = 12
}
