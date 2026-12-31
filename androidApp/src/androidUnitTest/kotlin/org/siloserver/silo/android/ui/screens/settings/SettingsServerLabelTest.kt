package org.siloserver.silo.android.ui.screens.settings

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The server the Settings account card names: it used to show the address of a named server. */
class SettingsServerLabelTest {
    @Test
    fun aNamedServerShowsItsNameAndAnUnnamedOneItsHost() {
        val address = "https://media.example.com:8443/silo"

        assertEquals("Harbor House", SettingsUiState(serverUrl = address, serverName = "Harbor House").serverLabel)
        assertEquals("media.example.com:8443", SettingsUiState(serverUrl = address).serverLabel)
        assertNull(SettingsUiState().serverLabel)
    }
}
