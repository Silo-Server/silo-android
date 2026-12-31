package org.siloserver.silo.common.livetv

import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import org.siloserver.silo.livetv.LiveTvStore
import org.siloserver.silo.network.IdentityTransitionBarrier

/**
 * Keeps the profile's Live TV state in step with the app.
 *
 * A server, account or profile switch drops everything the store holds, at
 * once and whether or not the app is in front: no channel, favorite or last
 * channel of one profile may show for the next. That subscription lives as
 * long as the process, so a switch made while the app is in the background
 * (a sign-out from a notification, an expired session) is not missed.
 *
 * While the app is in front the capability is read and the `tv` events are
 * followed, so the Live TV entry appears when an administrator turns TV
 * channels on, and every open guide and tuned channel hears of lineup and
 * schedule changes.
 *
 * Each app adds it to the process lifecycle.
 */
class LiveTvForegroundStarter(
    private val store: LiveTvStore,
    /** One element per profile switch ([org.siloserver.silo.repository.ProfileRepository.profileSwitches]). */
    private val profileSwitches: Flow<Unit>,
    private val identityTransitions: IdentityTransitionBarrier,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
) : DefaultLifecycleObserver {
    private var inFront = false
    private var followJob: Job? = null

    /** The identity generation the store's contents were read under. */
    private var heldGeneration = identityTransitions.generation.value

    init {
        scope.launch { profileSwitches.collect { identityChanged() } }
        scope.launch {
            identityTransitions.generation.collect { generation ->
                if (generation != heldGeneration) identityChanged()
            }
        }
    }

    override fun onStart(owner: LifecycleOwner) {
        inFront = true
        // A transition whose signal has not been delivered yet still counts.
        if (identityTransitions.generation.value != heldGeneration) identityChanged() else follow()
    }

    override fun onStop(owner: LifecycleOwner) {
        inFront = false
        followJob?.cancel()
        followJob = null
        store.disconnectRealtime()
    }

    private fun identityChanged() {
        heldGeneration = identityTransitions.generation.value
        followJob?.cancel()
        followJob = null
        store.reset()
        if (inFront) follow()
    }

    private fun follow() {
        followJob?.cancel()
        val expected = heldGeneration
        followJob = scope.launch {
            // Generation advances before credentials change. Wait for the mutation
            // to finish, then release the barrier before starting any network work.
            identityTransitions.withCurrentGeneration(expected) { Unit } ?: return@launch
            store.connectRealtime()
            try {
                store.refreshCapability()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // A failed probe keeps the entry hidden; the next visit asks again.
            }
        }
    }
}
