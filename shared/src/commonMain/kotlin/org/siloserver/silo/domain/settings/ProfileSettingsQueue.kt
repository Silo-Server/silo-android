package org.siloserver.silo.domain.settings

import org.siloserver.silo.network.AuthScopeSnapshot

/**
 * The queue settings are saved through: it keeps the order they were made in,
 * and a change the server hasn't got stays on this device until it has.
 */
interface ProfileSettingsQueue {
    /**
     * Saves [value] for [owner]'s whole profile, and with [clearDevice] then
     * removes this device's own value for [key]. "" is no language.
     */
    suspend fun save(key: String, value: String, clearDevice: Boolean, owner: AuthScopeSnapshot): Save

    /**
     * [save] for several settings at once, in this order. They are sent
     * together, also when they wait, so the server stores all of them or none.
     * A server that can't do that gets them one after the other. A newer change
     * to one of them that waits replaces only that one, and goes out with the rest.
     */
    suspend fun saveTogether(values: Map<String, String>, clearDevice: Boolean, owner: AuthScopeSnapshot): Save

    /** The values [owner]'s profile has changed for [keys] and not saved yet. */
    fun unsavedValues(owner: AuthScopeSnapshot, keys: Collection<String>): Map<String, String>

    /** Whether [owner]'s server has the setting [key], or null while that is unknown. */
    suspend fun stores(owner: AuthScopeSnapshot, key: String): Boolean?

    enum class Save {
        SAVED,

        /** Not saved yet. It is kept and sent again. */
        WAITING,

        /** The server doesn't accept it, so it isn't kept. */
        REFUSED,
    }
}
