package org.siloserver.silo.common.direct

import android.content.Context
import android.util.Log
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.siloserver.direct.Intent
import org.siloserver.silo.common.settings.PlayerSettingsStore
import org.siloserver.silo.model.catalog.isAudiobookItemType
import org.siloserver.silo.model.catalog.isBookLikeItemType
import org.siloserver.silo.model.catalog.isPodcastItemType
import org.siloserver.silo.model.server.ServerEntry
import org.siloserver.silo.network.AccessChangeSignals
import org.siloserver.silo.network.DeviceMetadataProvider
import org.siloserver.silo.network.DurableLoginAuthorityProvider
import org.siloserver.silo.network.IdentityTransitionBarrier
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.apiv2.DirectConnectionsV2Api
import org.siloserver.silo.network.localroute.LocalRoutes
import org.siloserver.silo.repository.ServerIdentityRepository

/**
 * The process's Silo Direct coordinator, once [SiloDirectStarter] has started
 * it. Before that, and when it failed to start, every call does nothing and a
 * sign-out goes on without it.
 */
object SiloDirect {
    @Volatile
    var coordinator: SiloDirectCoordinator? = null
        private set

    internal fun install(coordinator: SiloDirectCoordinator) {
        this.coordinator = coordinator
    }

    /** The detail page of an item of [type] opened. Audio and reading items play nothing from here. */
    fun detailOpened(type: String?) {
        if (isAudiobookItemType(type) || isBookLikeItemType(type) || isPodcastItemType(type)) return
        coordinator?.noteIntent(Intent.DETAIL)
    }

    /** A Play, Resume or autoplay of on-device video was committed. */
    fun playCommitted() {
        coordinator?.noteIntent(Intent.PLAY)
    }

    /** See [SiloDirectCoordinator.signingOut]. */
    suspend fun <T> signingOut(entryId: String, accountId: String?, discard: suspend () -> T): T {
        val current = coordinator ?: return discard()
        return current.signingOut(entryId, accountId, discard)
    }
}

/**
 * Feeds [SiloDirectCoordinator] on Android, for the phone and TV apps alike:
 * the active server and its durable account from the registry (never a TV's
 * borrowed identity, which the registry does not hold), the device ID, the
 * connection path setting, the local route, foreground returns and access
 * changes. A server whose `server_id` is unknown is asked for it once per
 * foreground; the registry records the answer and the account is fed again.
 */
class SiloDirectStarter private constructor(
    private val registry: ServerRegistry,
    private val tokenManager: TokenManager,
    private val deviceMetadata: DeviceMetadataProvider?,
    private val identities: ServerIdentityRepository,
    private val settings: PlayerSettingsStore,
    private val accessChanges: AccessChangeSignals,
    private val identityTransitions: IdentityTransitionBarrier,
    private val coordinator: SiloDirectCoordinator,
    private val scope: CoroutineScope,
) : DefaultLifecycleObserver {

    /** [lifecycle] is the process lifecycle (`ProcessLifecycleOwner`). */
    fun start(lifecycle: Lifecycle) {
        SiloDirect.install(coordinator)
        scope.launch {
            // The generation moves on every sign-in, sign-out, profile switch
            // and borrowed identity, so a login that appears or ends is seen.
            combine(registry.activeEntry, registry.activeAccount, identityTransitions.generation) { _, _, _ -> }
                .collect { publishAccount() }
        }
        scope.launch {
            settings.connectionPathFlow
                .catch { Log.w(TAG, "connection path unreadable: ${it::class.simpleName}") }
                .collect { coordinator.connectionPath(connectionPathOf(it)) }
        }
        scope.launch {
            LocalRoutes.state.active.collect { coordinator.localRoute(it?.serverId) }
        }
        scope.launch {
            accessChanges.changes.collect { coordinator.invalidateCapability() }
        }
        lifecycle.addObserver(this)
    }

    override fun onStart(owner: LifecycleOwner) {
        scope.launch {
            identityRequests.withLock { probed.clear() }
            publishAccount()
        }
        coordinator.foreground(true)
    }

    override fun onStop(owner: LifecycleOwner) {
        coordinator.foreground(false)
    }

    private val updates = Mutex()
    private val identityRequests = Mutex()

    /** Entries (by ID and address) whose `server_id` was asked for since the last foreground. */
    private val probed = mutableSetOf<Pair<String, String>>()

    /** Tells the coordinator about the active account as it is now, one at a time. */
    private suspend fun publishAccount() {
        updates.withLock {
            val entry = registry.activeEntry.value
            val account = registry.activeAccount.value?.takeIf { entry != null && it.serverId == entry.id }
            val signedIn = entry != null && account != null && !account.needsSignIn &&
                tokenManager.loginSessionId(entry.id) != null
            val deviceId = try {
                deviceMetadata?.current()?.id
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            // A switch during the lookups publishes itself next.
            if (registry.activeEntry.value?.id != entry?.id) return
            coordinator.update(
                entry?.let {
                    DirectAccount(
                        entryId = it.id,
                        localAccountId = account?.localAccountId,
                        baseUrl = it.url,
                        deviceId = deviceId,
                        serverId = it.verifiedServerId,
                        userId = account?.serverUserId,
                        profileId = it.profileId,
                        signedIn = signedIn,
                    )
                },
            )
            if (entry != null && signedIn && entry.verifiedServerId.isNullOrBlank()) requestIdentity(entry)
        }
    }

    private fun requestIdentity(entry: ServerEntry) {
        scope.launch {
            val first = identityRequests.withLock { probed.add(entry.id to entry.url) }
            if (!first) return@launch
            // Recorded on the entry; the registry's update feeds the account again.
            identities.identityOf(entry)
        }
    }

    companion object {
        private const val TAG = "SiloDirect"

        /** A failure here costs Silo Direct, never the app: playback stays regular. */
        private val logFailures = CoroutineExceptionHandler { _, failure ->
            // Class name only: the message can carry the server's address.
            Log.w(TAG, "Silo Direct step failed: ${failure::class.simpleName}")
        }

        fun create(
            context: Context,
            registry: ServerRegistry,
            tokenManager: TokenManager,
            deviceMetadata: DeviceMetadataProvider?,
            identities: ServerIdentityRepository,
            authorities: DurableLoginAuthorityProvider,
            api: DirectConnectionsV2Api,
            settings: PlayerSettingsStore,
            accessChanges: AccessChangeSignals,
            identityTransitions: IdentityTransitionBarrier,
        ): SiloDirectStarter {
            val coordinator = SiloDirectCoordinator(
                // One coroutine at a time: the coordinator's state is confined to it.
                scope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1) + logFailures),
                clients = BundleDirectClient.factory(context),
                server = AndroidDirectServer(api, authorities),
                log = { Log.i(TAG, it) },
            )
            return SiloDirectStarter(
                registry = registry,
                tokenManager = tokenManager,
                deviceMetadata = deviceMetadata,
                identities = identities,
                settings = settings,
                accessChanges = accessChanges,
                identityTransitions = identityTransitions,
                coordinator = coordinator,
                scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + logFailures),
            )
        }
    }
}
