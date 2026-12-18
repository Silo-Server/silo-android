package org.siloserver.silo.android.ui.screens.settings

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Settings search and the Silo Direct Connection path row: found only while Playback shows the row. */
class SettingsSearchConnectionPathTest {
    private val queries = listOf("direct", "Direct only", "connection path", "Verbindungspfad", "nur direkt")

    private fun finds(query: String, shown: Boolean) = SettingsSearch(query).matches(
        *connectionPathSearchTerms(shown, label = "Verbindungspfad", directOnlyLabel = "Nur direkt"),
    )

    @Test
    fun theRowIsFoundByItsEnglishAndTranslatedNamesWhileItShows() {
        for (query in queries) assertTrue(finds(query, shown = true), query)
        assertFalse(finds("subtitles", shown = true))
    }

    @Test
    fun nothingIsFoundForTheRowWhileItDoesNotShow() {
        for (query in queries) assertFalse(finds(query, shown = false), query)
    }
}
