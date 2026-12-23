package org.siloserver.silo.common.ui

import androidx.annotation.StringRes
import java.text.Collator
import java.util.Locale
import org.siloserver.silo.common.R
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.model.settings.SettingKeys
import org.siloserver.silo.model.settings.SettingPresentationMetadata
import org.siloserver.silo.playback.canonicalSubtitleLanguage

/**
 * The languages subtitle search and AI subtitles offer, named in the
 * interface language. The list is the settings contract's subtitle catalog,
 * regional variants included, as on Apple: "Portuguese" alone finds nothing
 * at providers that file Brazilian and European Portuguese apart.
 */
object LanguageNames {

    /** Why a language leads a list. */
    enum class Hint(@param:StringRes val label: Int) {
        /** The viewer's subtitle language. */
        Preferred(R.string.subtitleSearch_preferred),

        /** The language spoken in the video. */
        Original(R.string.subtitleSearch_originalLanguage),
    }

    /** One language to pick; [hint] is set on the suggested ones. */
    data class Choice(val code: String, val name: String, val hint: Hint? = null)

    private val catalog: List<String> =
        SettingPresentationMetadata.suggestedValues(SettingKeys.PLAYBACK_SUBTITLE_LANGUAGE)

    /**
     * Providers file these under the base language, and the server passes the
     * tag to most of them unchanged: searching `en-US` misses what `en` finds.
     */
    private val notSearchable = setOf("en-US", "en-GB", "fr-CA", "es-419", "es-ES")

    /** Subtitle providers serve the added ones too; the settings catalog doesn't list them. */
    private val searchCatalog: List<String> = catalog - notSearchable + listOf("sr", "bs", "mk")

    /** The languages to search subtitles in, [preferred] first. */
    fun searchChoices(preferred: String?): List<Choice> =
        choices(searchCatalog, listOf(preferred to Hint.Preferred))

    /** The languages AI can write subtitles in: [preferred], then the [spoken] one, then the rest. */
    fun translationChoices(preferred: String?, spoken: String?): List<Choice> =
        choices(catalog, listOf(preferred to Hint.Preferred, spoken to Hint.Original))

    private fun choices(catalog: List<String>, suggestions: List<Pair<String?, Hint>>): List<Choice> {
        val locale = LocaleFormat.interfaceLocale()
        val suggested = suggestions
            .mapNotNull { (language, hint) -> listedCode(language, catalog)?.let { Choice(it, name(it, locale), hint) } }
            .distinctBy(Choice::code)
        val suggestedCodes = suggested.map(Choice::code)
        val collator = Collator.getInstance(locale)
        val others = catalog
            .filterNot(suggestedCodes::contains)
            .map { Choice(it, name(it, locale)) }
            .sortedWith { a, b -> collator.compare(a.name, b.name) }
        return suggested + others
    }

    /** The language a search opens on: [preferred] when it is listed, else its base language, else English. */
    fun searchCode(preferred: String?): String = listedCode(preferred, searchCatalog) ?: "en"

    /** [searchCode] for the AI subtitle list. */
    fun translationCode(preferred: String?): String = listedCode(preferred, catalog) ?: "en"

    /** The entry of [catalog] for [language]: its exact tag, else its base language. Bokmål and Nynorsk are Norwegian. */
    private fun listedCode(language: String?, catalog: List<String>): String? {
        val tag = canonicalTag(language) ?: return null
        val base = tag.substringBefore('-').let { if (it == "nb" || it == "nn") "no" else it }
        return catalog.firstOrNull { it.equals(tag, ignoreCase = true) }
            ?: base.takeIf(catalog::contains)
    }

    /**
     * The name of any language tag or 2- or 3-letter code a track or search
     * result carries. A code without a name shows in capitals. Null when the
     * language is missing or undetermined.
     */
    fun displayName(code: String?): String? =
        canonicalTag(code)?.let { name(it, LocaleFormat.interfaceLocale()) }

    private fun name(tag: String, locale: Locale): String {
        val name = Locale.forLanguageTag(tag).getDisplayName(locale)
        return if (name.isBlank() || name.equals(tag, ignoreCase = true)) {
            tag.uppercase(Locale.ROOT)
        } else {
            name.replaceFirstChar { it.titlecase(locale) }
        }
    }

    /** `eng` → `en`, `por_BR` → `pt-BR`. */
    private fun canonicalTag(code: String?): String? {
        val primary = canonicalSubtitleLanguage(code) ?: return null
        val subtags = code.orEmpty().trim().replace('_', '-').substringAfter('-', "")
        return if (subtags.isEmpty()) primary else "$primary-$subtags"
    }
}
