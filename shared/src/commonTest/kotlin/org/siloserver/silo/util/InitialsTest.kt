package org.siloserver.silo.util

import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.siloserver.silo.model.catalog.personInitials

class InitialsTest {

    @Test
    fun keepsTheFirstCharacterWhole() {
        assertEquals("A", "alice".firstInitial())
        assertEquals("\uD83D\uDC3B", "\uD83D\uDC3B Bear".firstInitial())
        assertEquals("\uD83C\uDDE8\uD83C\uDDE6", "\uD83C\uDDE8\uD83C\uDDE6 Canada".firstInitial())
        assertEquals("E\u0301", "e\u0301lodie".firstInitial())
        assertNull("  ".firstInitial())
    }

    @Test
    fun followsTheGivenLanguage() {
        val turkish = Locale.forLanguageTag("tr")
        assertEquals("\u0130", "irem".firstInitial(turkish))
        assertEquals("I", "\u0131rmak".firstInitial(turkish))
        assertEquals("A", "ay\u015fe".firstInitial(turkish))
        assertEquals("I", "irem".firstInitial())
    }

    @Test
    fun personInitialsKeepBothCharactersWhole() {
        assertEquals("\uD83D\uDC3BS", personInitials("\uD83D\uDC3B smith"))
        assertEquals("HF", personInitials("Harrison Ford"))
    }
}
