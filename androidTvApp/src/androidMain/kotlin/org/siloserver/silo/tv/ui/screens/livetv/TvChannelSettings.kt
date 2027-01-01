package org.siloserver.silo.tv.ui.screens.livetv

import org.siloserver.silo.common.settings.PlayerSettingsStore

/**
 * The player settings of an open channel. Under a phone's login they are that profile's, read from the server for
 * as long as the login lasts: what it reads or the viewer changes then is never saved, here or on the server.
 */
class TvChannelSettings(
    private val saved: PlayerSettingsStore,
    private val borrowedLogin: () -> String?,
    private val unsaved: () -> PlayerSettingsStore,
) {
    private var borrowed: Pair<String, PlayerSettingsStore>? = null

    val isBorrowed: Boolean get() = borrowedLogin() != null

    @Synchronized
    fun current(): PlayerSettingsStore {
        val login = borrowedLogin() ?: return saved.also { borrowed = null }
        return (borrowed?.takeIf { it.first == login } ?: (login to unsaved()).also { borrowed = it }).second
    }
}
