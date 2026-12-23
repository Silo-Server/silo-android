package org.siloserver.silo.model.settings

import org.siloserver.silo.common.i18n.SharedString
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.playback.canonicalSubtitleLanguage
import java.util.Locale

/** Alias-aware identity that retains explicit script and region subtags. */
internal fun canonicalLanguageIdentity(tag: String): String {
    val parts = tag.replace('_', '-').split('-').toMutableList()
    if (parts.isEmpty()) return tag.lowercase(Locale.ROOT)

    val primary = parts.first().lowercase(Locale.ROOT)
    val canonicalPrimary = if (primary.length == 3) {
        Locale.getISOLanguages().firstOrNull { twoLetter ->
            runCatching {
                Locale.forLanguageTag(twoLetter).isO3Language.equals(primary, ignoreCase = true)
            }
                .getOrDefault(false)
        } ?: primary
    } else {
        primary
    }
    parts[0] = canonicalPrimary
    return parts.joinToString("-").lowercase(Locale.ROOT)
}

/**
 * Presentation adapter for the generated settings language catalogs.
 *
 * `language_tag` stays open: the generated list is a stable floor, the server
 * may add deployment-observed tags, and an exact current value is always kept
 * selectable. Labels are the platform's language names in the interface
 * language ([UiText.LanguageName]) rather than a hand-written English table
 * that can drift between phone, TV, web, and Apple clients.
 */
object LanguageOptions {
    /** Wire value meaning "no preference"; the server stores this as null. */
    const val UNSET = ""

    /**
     * Wire value meaning "play each item in its original language" (manifest
     * revision 9). With no audio language set the server already plays the
     * original language, so both read as the audio setting's unset label;
     * this one exists so a device can choose it over a profile's language.
     */
    const val ORIGINAL = "x-silo-original"

    /** `x-silo-original`, its legacy spelling `original`, and Jellyfin's `OriginalLanguage`. */
    fun isOriginalLanguage(value: String?): Boolean =
        value?.trim()?.lowercase() in originalLanguageAliases

    /**
     * Contract revision whose language floor the pickers offer. Revision 8
     * added regional and script tags (`zh-Hans`, `en-US`, ...); this client
     * has not adopted them yet, so the picker keeps the revision-7 floor even
     * though the generated bindings now carry the newer entries. Exact current
     * and server-suggested values stay selectable regardless.
     */
    internal const val FLOOR_REVISION = 7

    fun namedOptions(
        key: String,
        currentValue: String? = null,
        runtimeValues: List<String> = emptyList(),
    ): List<Pair<String, UiText>> {
        val values = mutableListOf<String>()
        val indexByLanguage = mutableMapOf<String, Int>()

        fun add(rawValue: String, replaceAlias: Boolean) {
            val value = rawValue.trim()
            if (!isPreservableTag(value)) return
            val identity = canonicalLanguageIdentity(value)
            val existing = indexByLanguage[identity]
            if (existing != null) {
                if (replaceAlias) values[existing] = value
                return
            }
            indexByLanguage[identity] = values.size
            values += value
        }

        SettingPresentationMetadata.suggestedValues(key, FLOOR_REVISION).forEach { add(it, false) }
        runtimeValues.forEach { add(it, false) }
        currentValue?.let { add(it, true) }

        val named = values.map { it to UiText.LanguageName(it) }
        return if (key == SettingKeys.PLAYBACK_AUDIO_LANGUAGE) {
            listOf(ORIGINAL to unsetLabel(key)) + named
        } else {
            named
        }
    }

    /** Full picker list led by the contract's context-specific unset copy. */
    fun options(
        key: String,
        currentValue: String? = null,
        runtimeValues: List<String> = emptyList(),
    ): List<Pair<String, UiText>> =
        listOf(UNSET to unsetLabel(key)) +
            namedOptions(key, currentValue, runtimeValues).filterNot { it.first == ORIGINAL }

    fun label(wire: String?, key: String): UiText {
        if (wire.isNullOrBlank()) return unsetLabel(key)
        return if (isPreservableTag(wire)) UiText.LanguageName(wire) else unsetLabel(key)
    }

    /**
     * Translates values written by older builds that persisted English labels.
     * This compatibility map is not a picker catalog; new choices come only
     * from the generated contract and server response.
     */
    fun migrateLegacyValue(stored: String?): String = when {
        stored.isNullOrBlank() -> UNSET
        isOriginalLanguage(stored) -> ORIGINAL
        isPreservableTag(stored) -> stored
        else -> legacyEnglishLabels[stored] ?: UNSET
    }

    /** The setting's own words for no language (the manifest's `unset_label`). */
    private fun unsetLabel(key: String): UiText = UiText.Key(
        when (key) {
            SettingKeys.PLAYBACK_AUDIO_LANGUAGE -> SharedString.AudioLanguageUnset
            SettingKeys.PLAYBACK_SUBTITLE_LANGUAGE -> SharedString.SubtitleLanguageUnset
            SettingKeys.CATALOG_METADATA_LANGUAGE -> SharedString.MetadataLanguageUnset
            SettingKeys.UI_APP_LANGUAGE -> SharedString.AppLanguageUnset
            else -> SharedString.LanguageUnset
        },
    )

    private fun isPreservableTag(value: String): Boolean =
        value.isNotBlank() &&
            !value.equals("Off", ignoreCase = true) &&
            !value.equals("Default", ignoreCase = true) &&
            Regex("^[a-zA-Z]{2,3}([-_][a-zA-Z0-9]{1,8})*$").matches(value) &&
            canonicalSubtitleLanguage(value) != null

    private val originalLanguageAliases = setOf(ORIGINAL, "original", "originallanguage")

    private val legacyEnglishLabels = mapOf(
        "English" to "en",
        "Spanish" to "es",
        "French" to "fr",
        "German" to "de",
        "Japanese" to "ja",
        "Korean" to "ko",
        "Chinese" to "zh",
        "Portuguese" to "pt",
        "Italian" to "it",
        "Russian" to "ru",
    )
}
