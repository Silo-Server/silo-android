package org.siloserver.silo.common.player

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withTimeoutOrNull
import org.siloserver.silo.common.direct.SiloDirect
import org.siloserver.silo.common.settings.CONNECTION_PATH_DIRECT_ONLY
import org.siloserver.silo.common.settings.PlayerSettingsStore
import org.siloserver.silo.model.server.ServerEntry

/**
 * Audiobooks hand signed URLs straight to Media3. Neither Direct nor the
 * route-aware Local mount carries those URLs, even on the home network.
 * The account's choice applies independently of enrollment. Downloads
 * never need a streaming decision.
 */
internal class AudiobookConnectionPath(
    private val settings: PlayerSettingsStore,
    private val active: StateFlow<ServerEntry?>,
    scope: CoroutineScope,
) {
    enum class Access(val stopMessage: String?) {
        AUTOMATIC(null),
        DIRECT_ONLY(AudiobookPlayerErrors.DIRECT_UNAVAILABLE),
        VIEWER_CHANGED(AudiobookPlayerErrors.NO_ACTIVE_PROFILE),
    }

    private val owner = active.value
    private val accountId = owner?.accountId
    private val path = accountId?.let(settings::connectionPathFlow) ?: flowOf(null)

    private fun owns(entry: ServerEntry?): Boolean =
        owner != null && accountId != null && entry != null && entry.accountId == accountId &&
            entry.id == owner.id && entry.profileId == owner.profileId

    // Starts, late adoptions and the mid-stream stop all read the same observation.
    // Never default a cold start to Automatic before the saved value arrives.
    private val access = combine(active, path) { entry, value ->
        when {
            !owns(entry) -> Access.VIEWER_CHANGED
            value == CONNECTION_PATH_DIRECT_ONLY -> Access.DIRECT_ONLY
            else -> Access.AUTOMATIC
        }
    }.stateIn(scope, SharingStarted.Eagerly, null)
    val changes = access.filterNotNull()

    suspend fun current(): Access {
        val decision = access.value ?: changes.first()
        return if (owns(active.value)) decision else Access.VIEWER_CHANGED
    }

    suspend fun switchToAutomatic(): Boolean {
        if (!owns(active.value)) return false
        // A delayed switch belongs to this book. Never write another account's preference.
        if (!switchConnectionPathToAutomatic(settings, flowOf(accountId), SiloDirect.states)) return false
        // The coordinator and this player read the preference independently.
        // Its signal can arrive before ours, or there may be no coordinator.
        val observed = withTimeoutOrNull(SWITCH_TO_AUTOMATIC_WAIT_MS) {
            changes.first { it != Access.DIRECT_ONLY }
        }
        return observed == Access.AUTOMATIC && owns(active.value)
    }
}
