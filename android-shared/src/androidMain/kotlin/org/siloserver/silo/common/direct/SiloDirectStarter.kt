package org.siloserver.silo.common.direct

import android.Manifest
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.SystemClock
import android.util.Log
import androidx.annotation.RequiresPermission
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.siloserver.direct.ConnectionPath
import org.siloserver.direct.Intent
import org.siloserver.silo.common.player.PlaybackNetworkEvidenceProvider
import org.siloserver.silo.common.settings.PlayerSettingsStore
import org.siloserver.silo.common.settings.DIRECT_DEVICE_LIMIT
import org.siloserver.silo.common.settings.activeAccountIds
import org.siloserver.silo.model.catalog.isAudiobookItemType
import org.siloserver.silo.model.catalog.isBookItemType
import org.siloserver.silo.model.catalog.isBookLikeItemType
import org.siloserver.silo.model.catalog.isPodcastItemType
import org.siloserver.silo.model.server.AccountEntry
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
import org.siloserver.silo.repository.SignOutTarget

/**
 * The process's saved connection path and its Silo Direct coordinator when
 * available. A failed coordinator startup still leaves the setting in force.
 */
object SiloDirect {
    private val installed = MutableStateFlow<SiloDirectCoordinator?>(null)
    private val currentPath = MutableStateFlow<AccountConnectionPath?>(null)
    internal val savedPath = currentPath.asStateFlow()

    val coordinator: SiloDirectCoordinator? get() = installed.value

    /** Keep the latest read for playback and for a coordinator installed after it. */
    internal suspend fun followConnectionPaths(paths: Flow<AccountConnectionPath>) {
        paths.collect { currentPath.value = it }
    }

    /** The same policy at plan adoption and at the HTTP connection check. */
    internal val isDirectOnly: Boolean get() = coordinator?.isDirectOnly ?: (savedPath.value?.directOnly == true)

    /** Keep publishing setting changes to the player even without a Direct client. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val states: Flow<DirectState?> = installed.flatMapLatest { owner ->
        owner?.state ?: savedPath.map { held ->
            held?.let { DirectState(hasClient = false, reason = "no_coordinator", status = null, directOnly = it.directOnly) }
        }
    }

    /** The server refused to enroll this device because the account has its most devices on Direct: Settings says so. */
    val deviceLimitReached: Flow<Boolean> = states.map { it?.enrollRefusal == DIRECT_DEVICE_LIMIT }.distinctUntilChanged()

    /** Whether the active account has a client now: Settings shows its Direct connection speed only then. */
    val hasClient: Flow<Boolean> = states.map { it?.hasClient == true }.distinctUntilChanged()

    /** The open routes, oldest first. */
    private val openRoutes = java.util.concurrent.CopyOnWriteArrayList<org.siloserver.silo.common.player.PlaybackRoute>()

    /**
     * The route the debug broadcast describes: the newest that is still open,
     * which is the playing session's. A next-up session's route that closes
     * while another plays leaves the playing one in place.
     */
    val playing: org.siloserver.silo.common.player.PlaybackRoute? get() = openRoutes.lastOrNull()

    internal fun opened(route: org.siloserver.silo.common.player.PlaybackRoute) {
        openRoutes.remove(route)
        openRoutes.add(route)
    }

    internal fun closed(route: org.siloserver.silo.common.player.PlaybackRoute) {
        openRoutes.remove(route)
    }

    internal fun clearForTest() {
        openRoutes.clear()
        currentPath.value = null
    }

    /**
     * The process's plan action handler, which the playback side sets once its
     * video session manager exists. It reaches the coordinator installed
     * before or after it.
     */
    @Volatile
    var planActionHandler: DirectPlanActionHandler? = null
        set(value) {
            field = value
            coordinator?.planActionHandler = value
        }

    /** The starter installs the process's coordinator; tests install their own and null after. */
    fun install(coordinator: SiloDirectCoordinator?) {
        installed.value = coordinator
        planActionHandler?.let { coordinator?.planActionHandler = it }
    }

    /** The detail page of an item of [type] opened. Audio and reading items play nothing from here. */
    fun detailOpened(type: String?) {
        if (isBookItemType(type) || isAudiobookItemType(type) || isBookLikeItemType(type) || isPodcastItemType(type)) return
        coordinator?.noteIntent(Intent.DETAIL)
    }

    /** A Play, Resume or autoplay of on-device video was committed ([org.siloserver.silo.common.player.video.VideoPlaybackStartRequest.sendsPlayIntent]). */
    fun playCommitted() {
        coordinator?.noteIntent(Intent.PLAY)
    }

    /** See [SiloDirectCoordinator.signingOut]. */
    suspend fun signingOut(
        entryId: String,
        accountId: String?,
        signOutTarget: SignOutTarget,
        discard: suspend () -> Boolean,
    ): Boolean {
        val current = coordinator ?: return discard()
        return current.signingOut(entryId, accountId, signOutTarget, discard)
    }
}

/**
 * The account the coordinator is given: the saved entry and its signed-in
 * account. Its storage key comes from the server's verified `server_id` and
 * the account's server-side user ID only, never from the address or the
 * local IDs, which name the account on this device alone.
 */
internal fun directAccountOf(entry: ServerEntry?, account: AccountEntry?, deviceId: String?, signedIn: Boolean): DirectAccount? {
    entry ?: return null
    val own = account?.takeIf { it.serverId == entry.id }
    return DirectAccount(
        entryId = entry.id,
        localAccountId = own?.localAccountId,
        baseUrl = entry.url,
        deviceId = deviceId,
        serverId = entry.verifiedServerId,
        userId = own?.serverUserId,
        profileId = entry.profileId,
        signedIn = signedIn && own != null,
    )
}

/**
 * This flow, subscribed again after each failure: [unreadable] is told, and
 * the next read follows after a wait that doubles from one second to at
 * most [CONNECTION_PATH_RETRY_MAX_MS], and starts over after a read that
 * worked. A failed read must not end the collection, or no later change of
 * the setting or the account would reach Silo Direct for the rest of the
 * process.
 */
internal fun <T> Flow<T>.readAgainWhenUnreadable(unreadable: suspend FlowCollector<T>.(Throwable) -> Unit): Flow<T> = flow {
    var failures = 0
    emitAll(
        onEach { failures = 0 }.retryWhen { cause, _ ->
            unreadable(cause)
            delay((1_000L shl failures.coerceAtMost(5)).coerceAtMost(CONNECTION_PATH_RETRY_MAX_MS))
            failures++
            true
        },
    )
}

internal const val CONNECTION_PATH_RETRY_MAX_MS = 30_000L

/**
 * The connection path of each active saved account in turn, with the
 * account it was read for. The value belongs to the device and the account:
 * a profile switch or a new address changes nothing, and no account reads
 * `automatic`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun connectionPaths(
    accountIds: Flow<String?>,
    unreadable: (Throwable) -> Unit = {},
    read: (accountId: String) -> Flow<String>,
): Flow<AccountConnectionPath> =
    accountIds.distinctUntilChanged()
        .flatMapLatest { id ->
            if (id == null) return@flatMapLatest flowOf(AccountConnectionPath(null, ConnectionPath.AUTOMATIC))
            // Opening the store can itself throw. Retry only this login's read
            // so a switch cancels its backoff and starts the new read at once.
            flow { emitAll(read(id)) }
                .map { AccountConnectionPath(id, connectionPathOf(it)) }
                .readAgainWhenUnreadable {
                    // Publish the failure in order with the reads, including
                    // a successful retry that returns the same value.
                    emit(AccountConnectionPath(id, null))
                    unreadable(it)
                }
        }
        .distinctUntilChanged()

/** A null [path] means this account's setting is unreadable. */
internal data class AccountConnectionPath(val localAccountId: String?, val path: ConnectionPath?) {
    val directOnly: Boolean get() = path != ConnectionPath.AUTOMATIC
}

/**
 * Feeds [SiloDirectCoordinator] on Android, for the phone and TV apps alike:
 * the active server and its durable account from the registry (never a TV's
 * borrowed identity, which the registry does not hold), the device ID, the
 * account's connection path, the local route, foreground returns, network
 * returns and access changes.
 */
class SiloDirectStarter private constructor(
    private val context: Context,
    private val registry: ServerRegistry,
    private val tokenManager: TokenManager,
    private val deviceMetadata: DeviceMetadataProvider?,
    private val accessChanges: AccessChangeSignals,
    private val identityTransitions: IdentityTransitionBarrier,
    private val coordinator: SiloDirectCoordinator,
    private val scope: CoroutineScope,
) : DefaultLifecycleObserver {

    /** [lifecycle] is the process lifecycle (`ProcessLifecycleOwner`). */
    @RequiresPermission(Manifest.permission.ACCESS_NETWORK_STATE)
    fun start(lifecycle: Lifecycle) {
        SiloDirect.install(coordinator)
        scope.launch {
            // The generation moves on every sign-in, sign-out, profile switch
            // and borrowed identity, so a login that appears or ends is seen.
            combine(registry.activeEntry, registry.activeAccount, identityTransitions.generation) { _, _, _ -> }
                .collect { publishAccount() }
        }
        scope.launch {
            SiloDirect.savedPath.filterNotNull().collect { (accountId, path) ->
                if (path == null) coordinator.invalidateConnectionPath(accountId)
                else coordinator.connectionPath(path, accountId)
            }
        }
        scope.launch {
            LocalRoutes.state.active.collect { coordinator.localRoute(it?.serverId) }
        }
        scope.launch {
            accessChanges.changes.collect { coordinator.invalidateCapability() }
        }
        lifecycle.addObserver(this)
        runCatching {
            context.getSystemService(ConnectivityManager::class.java)?.registerDefaultNetworkCallback(DefaultNetworkCallback())
        }.onFailure { Log.w(TAG, "no network callback: ${it::class.simpleName}") }
    }

    override fun onStart(owner: LifecycleOwner) {
        scope.launch { publishAccount() }
        coordinator.foreground()
    }

    override fun onStop(owner: LifecycleOwner) {
        coordinator.background()
    }

    private val updates = Mutex()

    /** Tells the coordinator about the active account as it is now, one at a time. */
    private suspend fun publishAccount() {
        updates.withLock {
            val entry = registry.activeEntry.value
            val account = registry.activeAccount.value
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
            coordinator.update(directAccountOf(entry, account, deviceId, signedIn))
        }
    }

    /** The default network came up or changed: a capability fetch that got no answer is tried again. */
    private inner class DefaultNetworkCallback : ConnectivityManager.NetworkCallback() {
        private var network: Network? = null

        override fun onAvailable(network: Network) {
            if (network == this.network) return
            this.network = network
            coordinator.networkAvailable()
        }

        override fun onLost(network: Network) {
            if (network == this.network) this.network = null
        }
    }

    companion object {
        private const val TAG = "SiloDirect"

        /** A failure here costs Silo Direct, never the app. */
        private val logFailures = CoroutineExceptionHandler { _, failure ->
            // Class name only: the message can carry the server's address.
            Log.w(TAG, "Silo Direct step failed: ${failure::class.simpleName}")
        }

        /** Start before resolving any Direct dependencies, so rule 5 survives a startup failure. */
        fun watchConnectionPath(registry: ServerRegistry, settings: PlayerSettingsStore) {
            CoroutineScope(SupervisorJob() + Dispatchers.Default + logFailures).launch {
                val paths = connectionPaths(
                    registry.activeAccountIds(),
                    unreadable = { Log.w(TAG, "connection path unreadable: ${it::class.simpleName}") },
                    read = settings::connectionPathFlow,
                )
                SiloDirect.followConnectionPaths(paths)
            }
        }

        fun create(
            context: Context,
            registry: ServerRegistry,
            tokenManager: TokenManager,
            deviceMetadata: DeviceMetadataProvider?,
            identities: ServerIdentityRepository,
            authorities: DurableLoginAuthorityProvider,
            api: DirectConnectionsV2Api,
            accessChanges: AccessChangeSignals,
            identityTransitions: IdentityTransitionBarrier,
            network: PlaybackNetworkEvidenceProvider,
            routeComparisons: DirectRouteComparisonStore,
        ): SiloDirectStarter {
            val coordinator = SiloDirectCoordinator(
                // One coroutine at a time: the coordinator's state is confined to it.
                scope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1) + logFailures),
                clients = BundleDirectClient.factory(context),
                server = AndroidDirectServer(api, authorities) { entryId ->
                    registry.entries.value.firstOrNull { it.id == entryId }?.let { identities.verify(it) }
                },
                log = { Log.i(TAG, it) },
                handlers = Dispatchers.Default,
                // Counts the time asleep, which `System.nanoTime` and a coroutine's `delay` do not.
                now = SystemClock::elapsedRealtime,
                // A start waits until this coordinator has the login's saved path.
                awaitsConnectionPath = true,
                regularIsMuchFaster = { accountId ->
                    // Nothing is compared over the Local route, whose starts the client answers.
                    LocalRoutes.state.active.value == null &&
                        routeComparisons.current(accountId, comparisonNetworkKey(network.snapshot()))?.prefersRegular == true
                },
            )
            return SiloDirectStarter(
                context = context.applicationContext,
                registry = registry,
                tokenManager = tokenManager,
                deviceMetadata = deviceMetadata,
                accessChanges = accessChanges,
                identityTransitions = identityTransitions,
                coordinator = coordinator,
                scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + logFailures),
            )
        }
    }
}
