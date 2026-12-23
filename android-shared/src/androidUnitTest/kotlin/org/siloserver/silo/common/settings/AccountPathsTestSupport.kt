package org.siloserver.silo.common.settings

import java.lang.reflect.Proxy
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow

/** The connection path per saved account, as the real store keeps it; nothing else is implemented. */
internal class AccountPaths(
    private val delegate: PlayerSettingsStore = Proxy.newProxyInstance(
        PlayerSettingsStore::class.java.classLoader,
        arrayOf(PlayerSettingsStore::class.java),
    ) { _, method, _ -> throw UnsupportedOperationException(method.name) } as PlayerSettingsStore,
) : PlayerSettingsStore by delegate {
    private val paths = mutableMapOf<String, MutableStateFlow<String>>()

    private fun of(accountId: String) = paths.getOrPut(accountId) { MutableStateFlow(CONNECTION_PATH_AUTOMATIC) }

    override fun connectionPathFlow(accountId: String): Flow<String> = of(accountId)

    override suspend fun setConnectionPath(accountId: String, value: String) {
        of(accountId).value = value
    }

    fun values(): Map<String, String> = paths.mapValues { it.value.value }
}
