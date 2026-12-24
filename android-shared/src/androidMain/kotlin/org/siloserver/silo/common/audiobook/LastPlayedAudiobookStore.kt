package org.siloserver.silo.common.audiobook

import android.content.Context
import androidx.core.content.edit
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.siloserver.silo.common.store.AccountScopedKeys

/** The audiobook a profile last started, so a car can offer it before, or without, an answer from the server. */
@Serializable
data class LastPlayedAudiobook(
    val contentId: String,
    val libraryId: Int? = null,
    val title: String,
    val author: String? = null,
    val coverUrl: String? = null,
    val startedAtMs: Long,
)

/** Whose book it is: one record per server, account and profile. */
data class AudiobookListener(val serverId: String, val accountId: String, val profileId: String)

/**
 * One [LastPlayedAudiobook] per server, account and profile (silo-apple
 * `LastPlayedAudiobookStore`). The keys carry the account, so `AccountLocalData`
 * removes them when the account signs out.
 */
class LastPlayedAudiobookStore(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    fun save(listener: AudiobookListener, book: LastPlayedAudiobook) =
        prefs.edit { putString(key(listener), json.encodeToString(LastPlayedAudiobook.serializer(), book)) }

    fun get(listener: AudiobookListener): LastPlayedAudiobook? = prefs.getString(key(listener), null)
        ?.let { runCatching { json.decodeFromString(LastPlayedAudiobook.serializer(), it) }.getOrNull() }

    /** Forgets [contentId], for a book marked finished; a book started since stays. */
    fun clear(listener: AudiobookListener, contentId: String) {
        if (get(listener)?.contentId == contentId) prefs.edit { remove(key(listener)) }
    }

    private fun key(listener: AudiobookListener) =
        AccountScopedKeys.identity(listener.serverId, listener.accountId, listener.profileId)

    companion object {
        const val PREFS_NAME = "silo_last_played_audiobook"
    }
}
