package org.siloserver.silo.common.settings

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.siloserver.silo.network.AuthScopeSnapshot

/** Preferences that are never written to a file. */
internal class MemoryPreferences : DataStore<Preferences> {
    private val current = MutableStateFlow(emptyPreferences())
    private val writes = Mutex()

    override val data: Flow<Preferences> = current

    override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
        writes.withLock { transform(current.value).also { current.value = it } }
}

/** For settings the server is not told of. */
internal object NoServerSettingsFlusher : ServerSettingsFlusher {
    override fun enqueue(
        profileId: String, key: String, value: String, serverUrl: String, authority: AuthScopeSnapshot?, scope: SettingWriteScope,
    ) = Unit

    override fun enqueueDelete(
        profileId: String, key: String, serverUrl: String, authority: AuthScopeSnapshot?, onlyWhereStoredPerProfile: Boolean,
    ) = Unit

    override suspend fun flushNow() = Unit
}
