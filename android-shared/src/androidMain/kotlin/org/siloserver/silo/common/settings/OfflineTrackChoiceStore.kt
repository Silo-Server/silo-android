package org.siloserver.silo.common.settings

import android.content.Context
import kotlinx.serialization.KSerializer
import org.siloserver.silo.common.store.AccountScopedKeys
import org.siloserver.silo.model.playback.OfflineTrackChoice
import org.siloserver.silo.network.SiloJson

/** Whose choice for which series. [accountId] is this device's own id for the signed-in account. */
data class OfflineTrackChoiceKey(
    val serverId: String,
    val accountId: String,
    val profileId: String,
    val seriesKey: String,
)

/**
 * The audio and subtitle choices of series with downloads, kept on this device
 * so they work with no connection. A write is readable at once and reaches the
 * disk in the background: picks are made on the player's main thread.
 */
interface OfflineTrackChoiceStore {
    fun read(kind: String, key: OfflineTrackChoiceKey): String?
    fun write(kind: String, key: OfflineTrackChoiceKey, value: String)

    /** Every key of [kind] kept for an account's profiles. */
    fun keys(kind: String, accountId: String): List<OfflineTrackChoiceKey>
}

internal fun <T> OfflineTrackChoiceStore.load(
    kind: String,
    key: OfflineTrackChoiceKey,
    choice: KSerializer<T>,
): OfflineTrackChoice<T> =
    read(kind, key)
        ?.let { runCatching { SiloJson.decodeFromString(OfflineTrackChoice.serializer(choice), it) }.getOrNull() }
        ?: OfflineTrackChoice()

internal fun <T> OfflineTrackChoiceStore.save(
    kind: String,
    key: OfflineTrackChoiceKey,
    choice: KSerializer<T>,
    value: OfflineTrackChoice<T>,
) = write(kind, key, SiloJson.encodeToString(OfflineTrackChoice.serializer(choice), value))

/**
 * Each key carries its account's token, so signing out deletes that account's
 * choices with its other data (`AccountLocalData`).
 */
class SharedPreferencesOfflineTrackChoiceStore(context: Context) : OfflineTrackChoiceStore {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun read(kind: String, key: OfflineTrackChoiceKey): String? = prefs.getString(id(kind, key), null)

    override fun write(kind: String, key: OfflineTrackChoiceKey, value: String) {
        prefs.edit().putString(id(kind, key), value).apply()
    }

    override fun keys(kind: String, accountId: String): List<OfflineTrackChoiceKey> =
        prefs.all.keys.mapNotNull { id ->
            val parts = id.split(SEPARATOR)
            if (parts.size != 5 || parts[1] != AccountScopedKeys.token(accountId) || parts[3] != kind) return@mapNotNull null
            OfflineTrackChoiceKey(parts[0], accountId, parts[2], parts[4])
        }

    private fun id(kind: String, key: OfflineTrackChoiceKey): String =
        listOf(key.serverId, AccountScopedKeys.token(key.accountId), key.profileId, kind, key.seriesKey).joinToString(SEPARATOR)

    companion object {
        const val PREFS_NAME = "offline_track_choices"
        private const val SEPARATOR = "\u001f"
    }
}
