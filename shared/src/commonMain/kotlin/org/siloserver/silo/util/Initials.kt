package org.siloserver.silo.util

import java.text.BreakIterator
import java.util.Locale

/**
 * The first character of this name as a reader sees it, in upper case, for an
 * avatar without an image; null for a blank name. An emoji, a flag or a letter
 * with combining marks is several [Char]s and stays whole.
 *
 * A profile or account passes the interface language as [locale], so its "i"
 * is "İ" in Turkish. Names from the library keep the default.
 */
fun String.firstInitial(locale: Locale = Locale.ROOT): String? {
    val name = trim()
    if (name.isEmpty()) return null
    val characters = BreakIterator.getCharacterInstance().apply { setText(name) }
    return name.substring(0, characters.next()).uppercase(locale)
}
