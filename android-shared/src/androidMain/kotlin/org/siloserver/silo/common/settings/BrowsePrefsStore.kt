package org.siloserver.silo.common.settings

import android.content.Context
import androidx.core.content.edit
import kotlinx.serialization.json.Json
import org.siloserver.silo.catalog.filter.CatalogFilterState
import org.siloserver.silo.common.store.AccountScopedKeys
import org.siloserver.silo.network.ServerRegistry

/**
 * Persists browse filter + sort state per server, per account, per profile,
 * per library — mirrors iOS `BrowsePrefsStore`
 * (`ios.browsePrefs.<server>.<profile>.<lib>`, here
 * `<keyPrefix>.browsePrefs.<server>.@<account>.<profile>.<lib>`). Nothing is persisted without an active
 * profile, so anonymous browsing never leaks into a profile's saved state.
 *
 * The phone and TV apps each pass their own [keyPrefix] (`android`,
 * `androidtv`), as Apple keeps `ios.` / `tv.` / `mac.` apart.
 *
 * A Movies- or Series-scoped view of a mixed library saves under its own
 * `.type-<scope>` key, so the two views keep separate filters.
 *
 * Gated by a user-facing "Preserve sort & filters" toggle (default ON);
 * turning it off clears the saved state.
 */
class BrowsePrefsStore(
    context: Context,
    private val serverRegistry: ServerRegistry,
    private val keyPrefix: String = "android",
) {
    private val prefs = context.getSharedPreferences("browse_prefs", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    private fun profileBase(): String? {
        val serverId = serverRegistry.activeServerId.value ?: "default"
        val entry = serverRegistry.activeEntry.value
        val profileId = entry?.profileId?.takeIf { it.isNotBlank() } ?: return null
        val account = entry.accountId?.let { AccountScopedKeys.token(it) + "." }.orEmpty()
        return "$keyPrefix.browsePrefs.$serverId.$account$profileId"
    }

    private fun base(libraryId: Int?, mediaScope: String? = null): String? {
        val lib = libraryId?.toString() ?: "all"
        return profileBase()?.let { "$it.$lib" + (mediaScope?.let { ".type-$it" } ?: "") }
    }

    fun savedState(libraryId: Int?, mediaScope: String? = null): CatalogFilterState? {
        if (!preserveEnabled(libraryId, mediaScope)) return null
        val key = base(libraryId, mediaScope) ?: return null
        val raw = prefs.getString("$key.state", null) ?: return null
        return runCatching { json.decodeFromString<CatalogFilterState>(raw) }.getOrNull()
    }

    fun saveState(libraryId: Int?, state: CatalogFilterState, mediaScope: String? = null) {
        if (!preserveEnabled(libraryId, mediaScope)) return
        val key = base(libraryId, mediaScope) ?: return
        prefs.edit { putString("$key.state", json.encodeToString(state)) }
    }

    /** Default ON when the key is absent (iOS parity). */
    fun preserveEnabled(libraryId: Int?, mediaScope: String? = null): Boolean {
        val key = base(libraryId, mediaScope) ?: return false
        return prefs.getBoolean("$key.preserve", true)
    }

    fun setPreserveEnabled(libraryId: Int?, enabled: Boolean, mediaScope: String? = null) {
        val key = base(libraryId, mediaScope) ?: return
        prefs.edit {
            putBoolean("$key.preserve", enabled)
            if (!enabled) remove("$key.state")
        }
    }

    /** The library this profile last picked on the Libraries tab; null before any pick. */
    fun lastLibraryId(): Int? {
        val key = "${profileBase() ?: return null}.lastLibrary"
        return if (prefs.contains(key)) prefs.getInt(key, 0) else null
    }

    fun rememberLastLibrary(libraryId: Int) {
        val base = profileBase() ?: return
        prefs.edit { putInt("$base.lastLibrary", libraryId) }
    }

    /**
     * Whether the library had collections when they last loaded for this
     * profile, so the phone Libraries dock opens with the right sections and
     * never gains or loses one on screen (iOS `LibraryCollectionPresence`).
     * Unknown libraries, and browsing without a profile, show Collections.
     */
    fun hasCollections(libraryId: Int): Boolean {
        val key = base(libraryId) ?: return true
        return prefs.getBoolean("$key.hasCollections", true)
    }

    fun rememberHasCollections(libraryId: Int, hasCollections: Boolean) {
        val key = base(libraryId) ?: return
        if (prefs.getBoolean("$key.hasCollections", true) == hasCollections) return
        prefs.edit { putBoolean("$key.hasCollections", hasCollections) }
    }
}
