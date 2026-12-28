package org.siloserver.silo.common.settings

import android.content.Context
import androidx.core.content.edit
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.siloserver.silo.common.store.AccountScopedKeys
import java.util.concurrent.ConcurrentHashMap

/**
 * Unsent settings writes, kept while another profile is in use. Writes to this
 * device's own values are on disk, so closing the app doesn't lose them.
 * Sending one again can only repeat this device's value. A value for the whole
 * profile is in memory only: sent after a restart, it could replace a newer
 * one from another device.
 *
 * Owned by [DefaultServerSettingsFlusher]. Each list belongs to one server,
 * saved account and profile ([settingsOwnerKey]) and holds setting names and
 * values only: a write is sent with whatever sign-in that profile has then.
 */
interface SettingsWriteJournal {
    /** [owner]'s unsent writes, in the order they were made. */
    fun read(owner: String): List<JournaledSettingWrite>

    fun write(owner: String, writes: List<JournaledSettingWrite>)
}

/** One queued write. A null [value] clears this device's own value. */
@Serializable
data class JournaledSettingWrite(
    val key: String,
    /** The queue slot: a write for the whole profile rather than this device. */
    val profileLevel: Boolean = false,
    val value: String? = null,
    /** A profile write that also clears this device's own value. */
    val clearDevice: Boolean = false,
    val deviceWroteAfter: Boolean = false,
    /** A clear only for servers that store the key per profile. */
    val profileGated: Boolean = false,
    /** The device value such a clear replaced before it was sent. */
    val replacedValue: String? = null,
    val held: Boolean = false,
    /** The key whose write this one, for this device, goes out with. */
    val joins: String? = null,
    /** Whether that is the write for the whole profile. An entry that doesn't say belongs to this device's, the only one kept on disk. */
    val joinsProfile: Boolean = false,
) {
    /** Whether this clear belongs to a value for the whole profile in [writes]. The two are kept, or lost, together. */
    internal fun joinsProfileValueIn(writes: List<JournaledSettingWrite>): Boolean {
        if (value != null || !joinsProfile) return false
        val joined = writes.filter { it.key == joins && it.value != null }
        return joined.isNotEmpty() && joined.all { it.profileLevel }
    }
}

/** `AccountLocalData` deletes a signed-out account's lists by the account id in their names, and calls [retainAccounts]. */
class SharedPreferencesSettingsWriteJournal(context: Context) : SettingsWriteJournal {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun read(owner: String): List<JournaledSettingWrite> = onDisk(owner) + profileValues[owner].orEmpty()

    private fun onDisk(owner: String): List<JournaledSettingWrite> =
        prefs.getString(owner, null)?.let { stored ->
            // A list this build can't read is dropped with the next write, like a corrupt cache.
            runCatching { json.decodeFromString<List<JournaledSettingWrite>>(stored) }.getOrNull()
        }.orEmpty()

    override fun write(owner: String, writes: List<JournaledSettingWrite>) {
        val (values, device) = writes.partition { it.profileLevel && it.value != null || it.joinsProfileValueIn(writes) }
        if (values.isEmpty()) profileValues.remove(owner) else profileValues[owner] = values
        val next = if (device.isEmpty()) null else json.encodeToString(device)
        if (next == prefs.getString(owner, null)) return
        prefs.edit { if (next == null) remove(owner) else putString(owner, next) }
    }

    companion object {
        const val PREFS_NAME = "silo_settings_journal"
        private val json = Json { ignoreUnknownKeys = true }
        private val profileValues = ConcurrentHashMap<String, List<JournaledSettingWrite>>()

        /** Forgets the profile values of every account not in [live]. */
        fun retainAccounts(live: Set<String>) {
            profileValues.keys.removeAll { owner -> AccountScopedKeys.accountIdsIn(owner).any { it !in live } }
        }
    }
}
