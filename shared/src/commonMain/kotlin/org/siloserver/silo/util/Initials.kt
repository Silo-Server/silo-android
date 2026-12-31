package org.siloserver.silo.util

import java.text.BreakIterator

/**
 * The first character of this name as a reader sees it, in upper case, for an
 * avatar without an image; null for a blank name. An emoji, a flag or a letter
 * with combining marks is several [Char]s and stays whole.
 */
fun String.firstInitial(): String? {
    val name = trim()
    if (name.isEmpty()) return null
    val characters = BreakIterator.getCharacterInstance().apply { setText(name) }
    return name.substring(0, characters.next()).uppercase()
}
