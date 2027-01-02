package org.siloserver.silo.domain.settings

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import org.siloserver.silo.model.profile.Profile
import org.siloserver.silo.model.settings.EffectiveSettingValue
import org.siloserver.silo.model.settings.SettingKeys
import org.siloserver.silo.model.settings.SettingScope
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.repository.SettingsRepository
import org.siloserver.silo.repository.port.CatalogCacheScope
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * The profile-scoped half of the settings screens, shared by the phone and TV
 * apps.
 *
 * These preferences used to ride `PUT /profiles/{id}` as named columns. They
 * are canonical settings now: reads come from the batched effective endpoint
 * (so a value set from another device, or narrowed by policy, is what the
 * screen shows) and writes address `scope=profile` explicitly. Android no
 * longer depends on the profile endpoint accepting `subtitle_language`,
 * `subtitle_mode`, `show_forced_subtitles` or `preferred_metadata_language`,
 * even though the server still mirrors them until the cutover.
 *
 * Both apps route through this one class deliberately: the two settings
 * screens have drifted apart before, and a behavior that lives here cannot be
 * present on one and missing on the other.
 */
class ProfileSettingsController(
    private val repository: SettingsRepository,
    private val catalogLanguage: CatalogLanguageRevision = CatalogLanguageRevision(),
    private val captureAuthority: (suspend () -> AuthScopeSnapshot?)? = null,
    /** Saves through this queue, so a change made offline is kept. Null writes straight to the server. */
    private val queue: ProfileSettingsQueue? = null,
    private val invalidateCatalogMetadata: suspend () -> Unit = {},
) {

    /** Whether the connected server answered the canonical settings probe. */
    enum class Availability {
        /** Not probed yet. */
        UNKNOWN,
        AVAILABLE,
        /** Reachable server, failed probe — transient, retryable. */
        UNAVAILABLE,
    }

    /** The resolved profile preferences a settings screen renders. */
    data class Snapshot(
        /** BCP 47 tag; "" is "no subtitle preference". */
        val subtitleLanguage: String = "",
        /** Tried when a title has nothing in [subtitleLanguage]; "" for none. */
        val subtitleFallbackLanguage: String = "",
        /** One of "auto", "always", "off". */
        val subtitleMode: String = DEFAULT_SUBTITLE_MODE,
        val showForcedSubtitles: Boolean = true,
        /** BCP 47 tag; "" inherits the library metadata language. */
        val metadataLanguage: String = "",
        val audioLanguageSuggestions: List<String> = emptyList(),
        val subtitleLanguageSuggestions: List<String> = emptyList(),
        val metadataLanguageSuggestions: List<String> = emptyList(),
    ) {
        /** This with [values] in place of its own. */
        internal fun with(values: Map<String, String>): Snapshot = copy(
            subtitleLanguage = values[SettingKeys.PLAYBACK_SUBTITLE_LANGUAGE] ?: subtitleLanguage,
            subtitleFallbackLanguage = values[SettingKeys.PLAYBACK_SUBTITLE_FALLBACK_LANGUAGE] ?: subtitleFallbackLanguage,
            subtitleMode = values[SettingKeys.PLAYBACK_SUBTITLE_MODE]?.let(::normalizeSubtitleMode) ?: subtitleMode,
            showForcedSubtitles = values[SettingKeys.PLAYBACK_SHOW_FORCED_SUBTITLES]?.toBooleanStrictOrNull() ?: showForcedSubtitles,
            metadataLanguage = values[SettingKeys.CATALOG_METADATA_LANGUAGE] ?: metadataLanguage,
        )

        internal fun values(): Map<String, String> = mapOf(
            SettingKeys.PLAYBACK_SUBTITLE_LANGUAGE to subtitleLanguage,
            SettingKeys.PLAYBACK_SUBTITLE_FALLBACK_LANGUAGE to subtitleFallbackLanguage,
            SettingKeys.PLAYBACK_SUBTITLE_MODE to subtitleMode,
            SettingKeys.PLAYBACK_SHOW_FORCED_SUBTITLES to showForcedSubtitles.toString(),
            SettingKeys.CATALOG_METADATA_LANGUAGE to metadataLanguage,
        )
    }

    /** Probe result plus the values, so a screen loads both in one call. */
    data class LoadResult(
        val availability: Availability,
        val snapshot: Snapshot?,
        /** Whether the server has the fallback subtitle language, as it last said; null when it never did. */
        val subtitleFallbackSupported: Boolean?,
        /**
         * What this knows, by key: changes not saved yet, and else what the
         * server answered. A setting changed since the read began isn't in it.
         */
        private val known: Map<String, String>,
    ) {
        /** Whether this says which subtitle language the profile has, or that it has none. */
        val knowsSubtitleLanguage: Boolean get() = SettingKeys.PLAYBACK_SUBTITLE_LANGUAGE in known

        /** What to show where the screen shows [current], which stays for what this doesn't know. */
        fun shown(current: Snapshot): Snapshot = (snapshot ?: current).with(current.values() + known)

        /** [profile], which offline playback reads, with the subtitle settings this knows. */
        fun appliedTo(profile: Profile): Profile = profile.copy(
            subtitleLanguage = known[SettingKeys.PLAYBACK_SUBTITLE_LANGUAGE] ?: profile.subtitleLanguage,
            subtitleFallbackLanguage = known[SettingKeys.PLAYBACK_SUBTITLE_FALLBACK_LANGUAGE] ?: profile.subtitleFallbackLanguage,
            subtitleMode = known[SettingKeys.PLAYBACK_SUBTITLE_MODE]?.let(::normalizeSubtitleMode) ?: profile.subtitleMode,
            showForcedSubtitles = known[SettingKeys.PLAYBACK_SHOW_FORCED_SUBTITLES]?.toBooleanStrictOrNull() ?: profile.showForcedSubtitles,
        )
    }

    /** How often each setting was changed here, so a read that began before a change can't show over it, saved or not. */
    private val changes = MutableStateFlow(emptyMap<String, Int>())

    /**
     * The outcome of one setter: whether the write landed, and what the server
     * resolves for these keys now.
     *
     * [snapshot] is what the screen should render — it may differ from what the
     * user just chose when policy narrowed the value or a device-scoped row
     * shadows the profile one. Null means the write landed but the re-resolve
     * did not; the caller keeps its optimistic value rather than rolling back a
     * change that did take effect.
     *
     * [waiting] means it isn't saved yet but is kept and sent again: the caller
     * keeps its optimistic value too.
     */
    data class WriteResult(
        val succeeded: Boolean,
        val snapshot: Snapshot?,
        val waiting: Boolean = false,
    )

    /**
     * Probes the contract and, when the server speaks it, resolves the profile
     * keys. A failed *probe* leaves the snapshot null so the caller keeps
     * whatever it had; a successful probe with a failed resolve is reported as
     * [Availability.UNAVAILABLE] for the same reason.
     */
    suspend fun load(): LoadResult {
        val before = changes.value
        val unsavedBefore = unsavedValues()
        val availability = when (repository.contractCapabilities()) {
            is ApiResult.Success -> Availability.AVAILABLE
            is ApiResult.Error, is ApiResult.NetworkError -> Availability.UNAVAILABLE
        }
        val owner = captureAuthority?.invoke()
        val fallbackSupported = storesFallback(owner)
        var result = if (availability == Availability.AVAILABLE) repository.getEffectiveValues(readableKeys(owner), authority = owner) else null
        // Read after the server's answer, so a change that lands meanwhile is in one or the other.
        val unsaved = unsavedValues()
        // The answer can be older than a change that left the queue meanwhile.
        if (result is ApiResult.Success && !unsaved.keys.containsAll(unsavedBefore.keys)) {
            result = repository.getEffectiveValues(readableKeys(owner), authority = owner)
        }
        return if (result is ApiResult.Success) {
            val snapshot = snapshotOf(result.data).with(unsaved)
            LoadResult(availability, snapshot, fallbackSupported, snapshot.values().unchangedSince(before))
        } else {
            LoadResult(Availability.UNAVAILABLE, null, fallbackSupported, unsaved.unchangedSince(before))
        }
    }

    /**
     * Runs [discard], which drops unsaved changes and answers the server's
     * values for them, and returns those to show instead. Null when it answers
     * null. [availability] is what the last [load] found.
     */
    suspend fun discarding(
        availability: Availability,
        discard: suspend () -> Map<String, EffectiveSettingValue>?,
    ): LoadResult? {
        val before = changes.value
        val values = discard() ?: return null
        val server = PROFILE_KEYS.filter { it in values }.associateWith { values.stringOrEmpty(it) }
        return LoadResult(availability, null, null, server.unchangedSince(before))
    }

    private fun changed(key: String) = changes.update { it + (key to (it[key] ?: 0) + 1) }

    private fun Map<String, String>.unchangedSince(before: Map<String, Int>): Map<String, String> {
        val now = changes.value
        return filterKeys { now[it] == before[it] }
    }

    private suspend fun storesFallback(owner: AuthScopeSnapshot?): Boolean? =
        owner?.let { queue?.stores(it, SettingKeys.PLAYBACK_SUBTITLE_FALLBACK_LANGUAGE) }

    /** A server that lacks a key answers a read naming it with 404 for every key. */
    private suspend fun readableKeys(owner: AuthScopeSnapshot?): List<String> =
        if (storesFallback(owner) == true) PROFILE_KEYS else PROFILE_KEYS - SettingKeys.PLAYBACK_SUBTITLE_FALLBACK_LANGUAGE

    /**
     * The active profile's fallback subtitle language, a change not saved yet
     * included; "" for none, null when the server can't say. The server's
     * profile doesn't carry it.
     */
    suspend fun subtitleFallbackLanguage(): String? {
        val key = SettingKeys.PLAYBACK_SUBTITLE_FALLBACK_LANGUAGE
        val owner = captureAuthority?.invoke() ?: return null
        queue?.unsavedValues(owner, listOf(key))?.get(key)?.let { return it }
        if (storesFallback(owner) != true) return null
        val result = repository.getEffectiveValues(listOf(key), authority = owner)
        return (result as? ApiResult.Success)?.data?.stringOrEmpty(key)
    }

    private suspend fun unsavedValues(): Map<String, String> =
        captureAuthority?.invoke()?.let { queue?.unsavedValues(it, PROFILE_KEYS) }.orEmpty()

    /**
     * Re-resolves every profile key after a successful write.
     *
     * A stored value is not necessarily the effective one. Policy can narrow
     * or lock a setting (`playback.preferred_quality` carries a `ceiling`
     * today, and the response type has carried `constrained`/`stored_value`
     * since the contract landed), and a `profile_device` row for the same key
     * outranks the `profile` row these setters write — the resolver answers
     * with the device id attached. In both cases the PUT succeeds and changes
     * nothing the user can see, so keeping the optimistic value would leave
     * the screen asserting a preference playback is not using.
     *
     * Returns null when the re-resolve itself fails, which is not an error the
     * caller should surface: the write landed, and the optimistic value is
     * still the best guess until the next load.
     */
    private suspend fun reresolve(authority: AuthScopeSnapshot? = null): Snapshot? =
        when (val result = repository.getEffectiveValues(readableKeys(authority), authority = authority)) {
            is ApiResult.Success -> snapshotOf(result.data)
            is ApiResult.Error, is ApiResult.NetworkError -> null
        }

    /** [language] is a BCP 47 tag, or "" for no preference. */
    suspend fun setSubtitleLanguage(language: String): WriteResult =
        saveSubtitle(SettingKeys.PLAYBACK_SUBTITLE_LANGUAGE, language.trim().takeIf { it.isNotEmpty() }?.let(::JsonPrimitive))

    /** [language] is a BCP 47 tag, or "" for none. */
    suspend fun setSubtitleFallbackLanguage(language: String): WriteResult =
        saveSubtitle(SettingKeys.PLAYBACK_SUBTITLE_FALLBACK_LANGUAGE, language.trim().takeIf { it.isNotEmpty() }?.let(::JsonPrimitive))

    suspend fun setSubtitleMode(mode: String): WriteResult =
        saveSubtitle(SettingKeys.PLAYBACK_SUBTITLE_MODE, JsonPrimitive(normalizeSubtitleMode(mode)))

    suspend fun setShowForcedSubtitles(enabled: Boolean): WriteResult =
        saveSubtitle(SettingKeys.PLAYBACK_SHOW_FORCED_SUBTITLES, JsonPrimitive(enabled))

    /**
     * Always on, with the preferred [language] it picks subtitles by. Saved
     * together: if the server refuses, neither changes.
     */
    suspend fun setAlwaysOnWithLanguage(language: String): WriteResult {
        val values = linkedMapOf(
            SettingKeys.PLAYBACK_SUBTITLE_LANGUAGE to language.trim(),
            SettingKeys.PLAYBACK_SUBTITLE_MODE to ALWAYS_ON,
        )
        values.keys.forEach(::changed)
        val owner = captureAuthority?.invoke()
        if (captureAuthority != null && owner?.profileId == null) return WriteResult(false, null)
        if (queue != null && owner != null) return written(queue.saveTogether(values, clearDevice = true, owner), owner)
        // Without a queue, the mode only follows once the language is saved.
        val saved = setSubtitleLanguage(language)
        return if (saved.succeeded) setSubtitleMode(ALWAYS_ON) else saved
    }

    private suspend fun saveSubtitle(key: String, value: JsonElement?): WriteResult {
        changed(key)
        val owner = captureAuthority?.invoke()
        if (captureAuthority != null && owner?.profileId == null) return WriteResult(false, null)
        if (queue != null && owner != null) return queued(queue, key, (value as? JsonPrimitive)?.content.orEmpty(), clearDevice = true, owner)
        val result = if (value == null) repository.clearProfileValue(key, owner) else write(key, value, owner)
        if (result !is ApiResult.Success) return WriteResult(false, null)
        val cleanup = repository.clearProfileDeviceValue(key, owner)
        if (cleanup is ApiResult.Success) return resolved(cleanup, owner)

        // The profile edit already landed. A lost delete response does not
        // imply that a device override still shadows it.
        val readback = repository.getEffectiveValues(readableKeys(owner), authority = owner)
        if (readback !is ApiResult.Success) return WriteResult(false, null)
        val effective = readback.data[key] ?: return WriteResult(false, null)
        val device = SettingScope.PROFILE_DEVICE.wire
        if (effective.scope == device || effective.source == device) return WriteResult(false, null)
        return WriteResult(true, snapshotOf(readback.data))
    }

    /** [language] is a BCP 47 tag, or "" to inherit the library's language. */
    suspend fun setMetadataLanguage(language: String): WriteResult {
        changed(SettingKeys.CATALOG_METADATA_LANGUAGE)
        val authority = captureAuthority?.invoke()
        if (captureAuthority != null && authority?.profileId == null) return WriteResult(false, null)
        if (queue != null && authority != null) {
            return queued(queue, SettingKeys.CATALOG_METADATA_LANGUAGE, language.trim(), clearDevice = false, authority)
        }
        val result = writeLanguage(SettingKeys.CATALOG_METADATA_LANGUAGE, language, authority)
        // The write committed even if the following settings read is canceled.
        if (result is ApiResult.Success) onSaved(SettingKeys.CATALOG_METADATA_LANGUAGE, authority)
        return resolved(result, authority)
    }

    private suspend fun queued(
        queue: ProfileSettingsQueue,
        key: String,
        value: String,
        clearDevice: Boolean,
        owner: AuthScopeSnapshot,
    ): WriteResult = written(queue.save(key, value, clearDevice, owner), owner)

    private suspend fun written(save: ProfileSettingsQueue.Save, owner: AuthScopeSnapshot): WriteResult = when (save) {
        ProfileSettingsQueue.Save.SAVED -> WriteResult(succeeded = true, snapshot = reresolve(owner))
        ProfileSettingsQueue.Save.WAITING -> WriteResult(succeeded = false, snapshot = null, waiting = true)
        ProfileSettingsQueue.Save.REFUSED -> WriteResult(succeeded = false, snapshot = null)
    }

    /**
     * What follows from [key] being saved for [owner]'s profile, at once or by
     * a later retry: a new metadata language makes the stored titles stale.
     */
    suspend fun onSaved(key: String, owner: AuthScopeSnapshot?) {
        if (key != SettingKeys.CATALOG_METADATA_LANGUAGE) return
        catalogLanguage.changed(owner?.let { CatalogCacheScope(it.serverId, requireNotNull(it.profileId), it.accountId.orEmpty()) })
        // Complete durable invalidation even if the post-write reload is
        // canceled, so a later app launch cannot revive the old language.
        withContext(NonCancellable) {
            invalidateCatalogMetadata()
        }
    }

    private suspend fun resolved(write: ApiResult<Unit>, authority: AuthScopeSnapshot? = null): WriteResult =
        if (write is ApiResult.Success) {
            WriteResult(succeeded = true, snapshot = reresolve(authority))
        } else {
            WriteResult(succeeded = false, snapshot = null)
        }

    private suspend fun writeLanguage(key: String, language: String, authority: AuthScopeSnapshot? = null): ApiResult<Unit> {
        val tag = language.trim()
        // The store spells "no preference" as the empty string; the contract
        // spells it as no row at all (the server's language_tag validator
        // refuses ""). Clearing rather than writing null keeps the two the
        // same statement and matches how the server mirrors the legacy column.
        return if (tag.isEmpty()) repository.clearProfileValue(key, authority) else write(key, JsonPrimitive(tag), authority)
    }

    private suspend fun write(key: String, value: JsonElement, authority: AuthScopeSnapshot? = null): ApiResult<Unit> =
        when (val result = repository.setProfileValue(key, value, authority)) {
            is ApiResult.Success -> ApiResult.Success(Unit)
            is ApiResult.Error -> result
            is ApiResult.NetworkError -> result
        }

    private fun snapshotOf(effective: Map<String, EffectiveSettingValue>): Snapshot =
        Snapshot(
            subtitleLanguage = effective.stringOrEmpty(SettingKeys.PLAYBACK_SUBTITLE_LANGUAGE),
            subtitleFallbackLanguage = effective.stringOrEmpty(SettingKeys.PLAYBACK_SUBTITLE_FALLBACK_LANGUAGE),
            subtitleMode = normalizeSubtitleMode(
                effective.stringOrEmpty(SettingKeys.PLAYBACK_SUBTITLE_MODE),
            ),
            showForcedSubtitles = effective.boolOr(SettingKeys.PLAYBACK_SHOW_FORCED_SUBTITLES, true),
            metadataLanguage = effective.stringOrEmpty(SettingKeys.CATALOG_METADATA_LANGUAGE),
            audioLanguageSuggestions =
                effective[SettingKeys.PLAYBACK_AUDIO_LANGUAGE]?.suggestedValues.orEmpty(),
            subtitleLanguageSuggestions =
                effective[SettingKeys.PLAYBACK_SUBTITLE_LANGUAGE]?.suggestedValues.orEmpty(),
            metadataLanguageSuggestions =
                effective[SettingKeys.CATALOG_METADATA_LANGUAGE]?.suggestedValues.orEmpty(),
        )

    private companion object {
        const val DEFAULT_SUBTITLE_MODE = "auto"
        const val ALWAYS_ON = "always"
        val SUBTITLE_MODES = setOf("auto", ALWAYS_ON, "off")

        /**
         * Every profile-scoped key these screens read, in one round trip.
         *
         * Quality is deliberately absent: on Android the two quality axes are
         * device-scoped (the store owns them and "Reset Playback Overrides"
         * clears them), so a profile-scope write would be shadowed by this
         * device's own row and the picker would appear not to save.
         */
        val PROFILE_KEYS: List<String> = listOf(
            SettingKeys.PLAYBACK_AUDIO_LANGUAGE,
            SettingKeys.PLAYBACK_SUBTITLE_LANGUAGE,
            SettingKeys.PLAYBACK_SUBTITLE_FALLBACK_LANGUAGE,
            SettingKeys.PLAYBACK_SUBTITLE_MODE,
            SettingKeys.PLAYBACK_SHOW_FORCED_SUBTITLES,
            SettingKeys.CATALOG_METADATA_LANGUAGE,
        )

        fun normalizeSubtitleMode(value: String): String {
            val v = value.trim().lowercase()
            // The legacy empty string means unset, not a fourth mode.
            return if (v in SUBTITLE_MODES) v else DEFAULT_SUBTITLE_MODE
        }

        fun Map<String, EffectiveSettingValue>.stringOrEmpty(key: String): String {
            val value = this[key]?.value ?: return ""
            if (value is JsonNull) return ""
            return runCatching { value.jsonPrimitive.content }.getOrDefault("")
        }

        fun Map<String, EffectiveSettingValue>.boolOr(key: String, fallback: Boolean): Boolean {
            val value = this[key]?.value ?: return fallback
            return runCatching { value.jsonPrimitive.booleanOrNull }.getOrNull() ?: fallback
        }
    }
}
