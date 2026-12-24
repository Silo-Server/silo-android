package org.siloserver.silo.player

import java.util.Locale

/**
 * An audio track's own [title] without the codec, channel layout, bit rate and
 * language its row already shows: "Commentary (AC-3)" reads "Commentary" and
 * "TrueHD Atmos 7.1" reads "Atmos". Null when nothing else is left
 * ("DTS-HD MA 5.1", ffprobe's "ATSC A/52B (AC-3, E-AC-3)") and for a release
 * name. Only whole words go, so "Commentary by Isaac" keeps its "aac".
 *
 * Follows Apple's `TrackLabels.audioTitle`. [languageLocale] is the language
 * the row names [language] in; titles usually name it in English.
 */
fun meaningfulAudioTitle(title: String?, language: String?, languageLocale: Locale): String? {
    val original = title?.trim()?.takeUnless { it.isEmpty() || looksLikeReleaseName(it) } ?: return null
    // E-AC-3 titles say Atmos as "JOC".
    val saysAtmos = original.contains("atmos", ignoreCase = true)
    val withoutFormat = original
        .replace(audioTechnicalTerm, " ")
        .replace(jointObjectCoding, if (saysAtmos) " " else "Atmos")
    val remainder = withoutLanguage(withoutFormat, language, languageLocale)
        .replace(emptyBrackets, " ")
        .replace(whitespaceRun, " ")
        .trim { it.isWhitespace() || it in SEPARATORS }
        // "English (Commentary)" leaves its title in brackets.
        .let { text -> wholeBracketed.matchEntire(text)?.groupValues?.get(1)?.trim() ?: text }
    // A lone letter ("X" from "DTS:X") says nothing, nor does a name the demuxer made up.
    return remainder.takeIf { it.count(Char::isLetter) > 1 && !demuxerTrackName.matches(it) }
}

private fun withoutLanguage(text: String, language: String?, languageLocale: Locale): String {
    val englishName = trackLanguageEnglishName(language) ?: return text
    val names = listOfNotNull(trackLanguageDisplayName(language, languageLocale), englishName)
    return text.replace(word) { match ->
        val value = match.value
        // A code counts only when written as one ("ENG"), so "por" in a title stays.
        val isCode = value.length in 2..3 && value.all(Char::isUpperCase) && trackLanguageEnglishName(value) == englishName
        if (isCode || names.any { it.equals(value, ignoreCase = true) }) " " else value
    }
}

private const val SEPARATORS = "-–—_:/|,.+·•@"

/**
 * Codec names and their qualifiers, channel layouts ("5.1", "7.1.4", "6ch"),
 * bit rates, sample rates and bit depths, and ffprobe's codec descriptions,
 * which the server uses as the title of an untitled stream.
 */
private val audioTechnicalTerm = Regex(
    """(?<![0-9])(?<![0-9]\.)(?:\d\.\d(?:\.\d)?(?:\s?ch)?|\d+\s?ch(?:annels?)?)(?![0-9a-z])""" +
        """|(?<![0-9a-z.])\d+(?:[.,]\d+)?[\s-]?(?:[km]?(?:bps|b/s|bit/s)|k?hz|bits?)(?![a-z])""" +
        """|\b(?:atsc|a/52[ab]?|he-?aac(?:[\s-]?v2)?|aac[\s-]?lc|aac\s+latm|e?-?ac-?3|ec-?3|true[\s-]?hd|aac|flac|alac""" +
        """|opus|vorbis|mp[23]|pcm\s+(?:un)?signed\s+[\d|]+-bit\s+(?:little|big)-endian(?:\s+for\s+blu-ray\s+media)?""" +
        """|l?pcm(?:_[a-z0-9]+)?|dd\+?|ddp|stereo|mono|surround|dolby|digital(?:\s*plus)?|dca|mlp""" +
        """|advanced\s+audio\s+coding(?:\s+latm\s+syntax)?|coherent\s+acoustics|(?:free|apple)\s+lossless\s+audio\s+codec""" +
        """|interactive\s+audio\s+codec|mpeg\s+audio\s+layer\s+\d|meridian\s+lossless\s+packing""" +
        """|dts(?:-?hd)?(?:[\s:._-]*(?:ma|master\s+audio|hra?|high\s+resolution(?:\s+audio)?|es|x))?)(?![a-z])""",
    RegexOption.IGNORE_CASE,
)
private val jointObjectCoding = Regex("""\bjoc\b""", RegexOption.IGNORE_CASE)
private val word = Regex("""\p{L}+""")
private val emptyBrackets = Regex("""\([^\p{L}\p{N}]*\)|\[[^\p{L}\p{N}]*]""")
private val whitespaceRun = Regex("""\s+""")
private val wholeBracketed = Regex("""[(\[]([^()\[\]]+)[)\]]""")
private val demuxerTrackName = Regex("""(?:audio\s+)?track\s*\d+""", RegexOption.IGNORE_CASE)

/**
 * Release groups often stamp every track with the release name: it names the
 * video ("2160p", "x265") or runs together with a year ("Film.2021.BluRay").
 * A source on its own is no sign of one, so "Director's Commentary (Blu-ray)"
 * keeps its title.
 */
internal fun looksLikeReleaseName(title: String): Boolean =
    videoMarkers.any { title.contains(it, ignoreCase = true) } ||
        title.none(Char::isWhitespace) && year.containsMatchIn(title)

private val year = Regex("""(?<![0-9])(?:19|20)[0-9]{2}(?![0-9])""")
private val videoMarkers = listOf(
    "2160p", "1080p", "720p", "480p", "x264", "x265", "h.264", "h.265", "hevc", "10-bit", "hdr10", ".mkv", ".mp4",
)
