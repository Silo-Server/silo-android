package org.siloserver.silo.tv.cast

import android.util.Log
import java.io.Closeable
import java.net.ServerSocket
import java.net.Socket
import java.time.Instant
import java.util.UUID
import kotlin.properties.Delegates.observable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import org.siloserver.silo.cast.SiloCastChannelError
import org.siloserver.silo.cast.SiloCastChannelLaunchRequest
import org.siloserver.silo.cast.SiloCastCloseReason
import org.siloserver.silo.cast.SiloCastCommandReceipt
import org.siloserver.silo.cast.SiloCastControlCommand
import org.siloserver.silo.cast.SiloCastError
import org.siloserver.silo.cast.SiloCastFeature
import org.siloserver.silo.cast.SiloCastHello
import org.siloserver.silo.cast.SiloCastHandoffCancel
import org.siloserver.silo.cast.SiloCastHandoffCancelReason
import org.siloserver.silo.cast.SiloCastHandoffOffer
import org.siloserver.silo.cast.SiloCastHandoffReady
import org.siloserver.silo.cast.SiloCastLaunchRequest
import org.siloserver.silo.cast.SiloCastMessage
import org.siloserver.silo.cast.SiloCastNowPlayingSummary
import org.siloserver.silo.cast.SiloCastPeerRole
import org.siloserver.silo.cast.SiloCastPlaybackState
import org.siloserver.silo.cast.SiloCastProtocol
import org.siloserver.silo.common.cast.SiloCastFrame
import org.siloserver.silo.common.diagnostics.DiagnosticsCastLogger
import org.siloserver.silo.common.cast.SiloCastFrameBuffer
import org.siloserver.silo.common.cast.SiloCastNsdAdvertiser
import org.siloserver.silo.common.lan.SiloCastTls
import org.siloserver.silo.common.lan.SiloCastTlsSession
import org.siloserver.silo.common.livetv.LiveStreamCleanup
import org.siloserver.silo.model.livetv.TvChannel
import org.siloserver.silo.model.server.ServerEntry
import org.siloserver.silo.network.AndroidServerRegistry
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.network.IdentityTransitionBarrier
import org.siloserver.silo.network.IdentityTransitionPhase
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.tv.cast.TvSiloCastReceiverPolicy.CommandLog

/**
 * TV-side SiloCast receiver for the cross-platform v2 protocol shared with
 * silo-apple's TVControlReceiver:
 *
 * - Transport is TLS-PSK ([SiloCastTls]) over the advertised `_silocast._tcp`
 *   port. Up to [TvSiloCastReceiverPolicy.MAX_CONTROLLERS] controllers stay
 *   connected at once (phones, tablets, integrations), each with its own
 *   heartbeat, authorization and command budget. The player, the borrowed
 *   phone identity, the one in-flight handoff and the standby screen are
 *   shared by all of them.
 * - The TV sends `hello` immediately after the TLS handshake. The controller
 *   must reply within [AUTH_GRACE_MS]. A same-server controller is authorized
 *   directly; a different-server launch must first complete the temporary
 *   remote-playback handoff. Playback state is never sent before authorization.
 * - `launch`/`control` before authorization → `error unauthorized`.
 * - Heartbeat: the TV pings every [HEARTBEAT_INTERVAL_MS]; only a `pong`
 *   proves the controller can still receive, so only `pong` resets the
 *   missed counter. More than [MAX_MISSED_HEARTBEATS] misses → drop.
 * - One state tick every [STATE_INTERVAL_MS] (Apple's 500ms cadence) goes to
 *   every authorized controller, plus one after every accepted command.
 *   Errors go only to the controller that caused them.
 * - A deliberate teardown sends a `close` frame ahead of the FIN so the
 *   controller can tell "disconnected on purpose" from a dropped link; peers
 *   that list `close_reason` also learn why.
 * - A same-server phone offering the profile this TV is already signed in
 *   with gets `handoff_ready` at once and plays on the TV's own identity.
 *   A borrowed profile stays installed while its phone is connected, so the
 *   next title reuses it, and is handed back when that phone leaves, another
 *   controller takes over, or after [IDENTITY_IDLE_MS] with nothing playing.
 *   Reusing it needs the connection that completed the handoff or the resume
 *   token issued to it, since device IDs are self-reported.
 * - A handoff that would replace a title another profile is watching asks
 *   first (`replace_confirmation_required`) when the controller can ask.
 */
class TvSiloCastReceiver(
    private val advertiser: SiloCastNsdAdvertiser,
    private val serverRegistry: ServerRegistry,
    private val tokenManager: TokenManager,
    /** Reports sign-in, profile, server and borrowed-identity changes. */
    private val identityTransitions: IdentityTransitionBarrier,
    private val identityManager: RemotePlaybackIdentityManager,
    private val deviceNameProvider: () -> String,
    private val deviceIdProvider: () -> String,
    /** Suspends until the player's queued session teardown has finished. */
    private val awaitPlaybackTeardown: suspend () -> Unit,
    /** The same for a channel's live session, whose start may have to come back before it can be stopped. */
    private val awaitLiveTeardown: suspend () -> Unit = {},
    /** True while this TV is in a Watch Party, whose membership an identity swap would end. */
    private val inWatchParty: () -> Boolean = { false },
    /** The TV's own active profile name, for the replace prompt on a title it plays on its own identity. */
    private val ownProfileNameProvider: () -> String? = { null },
    private val nowMs: () -> Long = { android.os.SystemClock.elapsedRealtime() },
    /** Poster and synopsis for a content ID; see [SiloCastNowPlayingMetadataResolver]. */
    nowPlayingMetadataLoader: suspend (contentId: String, allowCached: Boolean) -> SiloCastNowPlayingMetadata? =
        { _, _ -> null },
    /**
     * Probes a saved server's deployment identity and records it on the entry,
     * returning it, or null when the server can't be reached or predates the
     * contract. See
     * [org.siloserver.silo.repository.ServerIdentityRepository.identityOf].
     */
    private val recordServerIdentity: suspend (ServerEntry) -> String? = { null },
    /** Reads a channel as the profile in use sees it. */
    private val findChannel: suspend (channelId: String) -> ApiResult<TvChannel> = { ApiResult.Error(404, "not_found", "") },
    wallClockMs: () -> Long = System::currentTimeMillis,
) {
    data class StandbyState(
        val controllerName: String?,
        val serverName: String?,
        /** Set while a handoff or launch prepares the incoming title. */
        val preparing: Preparing? = null,
        /** Other non-passive controllers waiting besides [controllerName]. */
        val otherControllerCount: Int = 0,
    ) {
        data class Preparing(
            val title: String?,
            val isSwitching: Boolean = false,
            val controllerName: String? = null,
        )
    }

    private val json = Json {
        encodeDefaults = false
        ignoreUnknownKeys = true
    }

    private var scope: CoroutineScope? = null
    private var serverSocket: ServerSocket? = null

    // Every connected controller by connection id, in acceptance order.
    // Guarded by the receiver lock.
    private val controllers = LinkedHashMap<String, ControllerSession>()
    private var controllerSequence: Long = 0

    // The one in-flight handoff. A newer offer from another controller
    // cancels it with `superseded`. Guarded by the receiver lock.
    private var pendingHandoff: PendingHandoff? by observable(null) { _, _, _ -> refreshStarting() }

    // Who may reuse the active borrowed identity without a new approval: the
    // connection whose handoff installed it, or whoever presents the resume
    // token issued to that connection. Guarded by the receiver lock.
    private var issuedIdentity: IssuedIdentity? = null

    private val _standbyState = MutableStateFlow<StandbyState?>(null)
    val standbyState: StateFlow<StandbyState?> = _standbyState.asStateFlow()

    private val _isStarting = MutableStateFlow(false)

    /** A phone is starting something: a title until its first picture, a channel until its player is there. */
    val isStarting: StateFlow<Boolean> = _isStarting.asStateFlow()

    // Server changes invalidate every handshake. Back only affects active
    // controllers, which we cannot identify until the peer sends its hello.
    private var receiverEpoch = 0L
    private val handBack = TvControlHandBack(nowMs)

    @Volatile
    private var activePlayer: ActivePlayer? = null
    private val volumeTracker = SiloCastVolumeTracker()
    private val launchRequestChannel = Channel<Launch>(capacity = 1)
    val launchRequests: Flow<Launch> = launchRequestChannel.receiveAsFlow()
    // The admitted launch on its way to the player, until its player registers
    // or the launch expires. Non-null holds off other launches and handoffs;
    // cleanup clears it only for its own launch.
    private var pendingLaunch: AdmittedLaunch? by observable(null) { _, _, _ -> refreshStarting() }
    private val openingLock = Mutex()
    // The launch whose player registered last. Its player registers again when
    // its screen is recreated (an activity restart), which is allowed only
    // while the identity it was admitted on is unchanged.
    private var registeredLaunch: AdmittedLaunch? = null
    // Counts sign-in, profile, server and borrowed-identity changes that affect
    // the identity in use. A launch stays current only while it is unchanged;
    // removing some other saved server does not count.
    private var identityRevision: Long = 0

    init {
        identityTransitions.installGate { transition ->
            if (transition.phase == IdentityTransitionPhase.WILL_CHANGE && transition.affectsCurrentIdentity) {
                synchronized(this@TvSiloCastReceiver) {
                    identityRevision += 1
                    controllers.values.filter { it.ownIdentityApproval != null }.forEach {
                        it.ownIdentityApproval = null
                        clearPreparing(it, refresh = false)
                    }
                    // Its lookup must not go on as somebody else.
                    pendingLaunch?.takeIf { it.isChannel }?.let(::dropStaleLocked)
                    refreshStandbyState()
                }
            }
        }
    }
    private var identityEndJob: Job? = null

    /** This TV is signed in as a phone's profile. What is shown and picked then is that profile's. */
    val isLent: StateFlow<Boolean> = identityManager.isLent

    /** Live TV is open, with its guide under whatever plays. Nobody can use that until the phone's login is gone. */
    @Volatile
    private var guideWaits = false
    // An audiobook, which phones don't see. Guarded by the receiver lock.
    private var book: Book? = null
    // A handoff that is stopping what plays to swap the login. Nothing may be launched under the old one meanwhile.
    private var swapping: PendingHandoff? = null
    // A scheduled end that has committed to ending this generation. It and
    // launch admission decide under the receiver lock, so a launch is never
    // admitted onto an identity whose end has started.
    private var endingGenerationId: String? = null
    // stop() cancels the receiver scope, so cleanup for a ready-but-unconsumed
    // temporary identity must have an owner that survives that cancellation.
    private val identityCleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Poster and synopsis for the playing title, sent with its state. */
    private val metadataScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val nowPlayingMetadata = SiloCastNowPlayingMetadataResolver(
        scope = metadataScope,
        load = { contentId, allowCached ->
            runCatching { nowPlayingMetadataLoader(contentId, allowCached) }
                .onFailure { if (it is CancellationException) throw it }
                .getOrNull()
        },
        nowEpochMs = wallClockMs,
        onChange = { metadataScope.launch { runRecovering("metadata state") { broadcastState() } } },
    )
    // Bumped by every start(). Handoffs tag the identity with the run that
    // claimed it, so stop()'s deferred cleanup can tell a returning phone's
    // claim from one made by the session it is tearing down.
    @Volatile
    private var receiverRun: Long = 0

    @Synchronized
    fun start() {
        if (scope != null) return
        receiverRun += 1
        DiagnosticsCastLogger.event("TV cast receiver started")
        val newScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = newScope
        newScope.launch {
            val socket = ServerSocket(0)
            // stop() can run while the socket is being created, and scope
            // cancellation can't interrupt that. Publish and advertise under the
            // lock only if this scope is still current; otherwise the stopped
            // receiver would keep listening and stay listed in Bonjour.
            val published = synchronized(this@TvSiloCastReceiver) {
                if (scope !== newScope) return@synchronized false
                serverSocket = socket
                refreshAdvertisement()
                true
            }
            if (!published) {
                runCatching { socket.close() }
                return@launch
            }
            Log.i(TAG, "SiloCast listening on ${socket.localPort} for ${SiloCastProtocol.serviceType}")
            acceptLoop(socket)
        }
        // Keep the Bonjour TXT record in sync with the active server while the
        // receiver runs (it stays up across server switches until onStop), and
        // drop the live controllers — their hellos were authorized against the
        // previous server, so keeping them would let an old-server remote drive
        // playback on the new one. Only a different server or advertised name
        // counts: profile and last-used updates rewrite the entry too, and
        // re-registering on a profile clear raced the stop() that follows it,
        // losing the Bonjour goodbye so the TV stayed listed after sign-out.
        newScope.launch {
            serverRegistry.activeEntry
                .distinctUntilChangedBy { it?.id to it?.displayName }
                .drop(1)
                .collect {
                    closeAllControllers(SiloCastCloseReason.Unauthorized)
                    identityManager.end()
                    // Re-advertises under the lock, and is a no-op once stop()
                    // has cleared the socket.
                    refreshAdvertisement()
                }
        }
        // Phones on another address of this server find the TV by its
        // deployment identity. Release builds record that identity only when
        // a phone pairs the TV, so a TV signed in any other way advertised
        // none and those phones didn't list it. Record it once per server
        // while the receiver runs; an unreachable server is tried again on
        // the next start.
        newScope.launch {
            serverRegistry.activeEntry
                .distinctUntilChangedBy { it?.id }
                .collect { entry ->
                    if (entry == null || !entry.verifiedServerId.isNullOrBlank()) return@collect
                    runRecovering("server identity check") {
                        if (recordServerIdentity(entry) != null) refreshAdvertisedIdentity()
                    }
                }
        }
        // One state tick for every controller, built once. These jobs are
        // roots of a SupervisorJob scope with no handler, so a throw would
        // crash the app; a failed tick or expiry is logged and skipped.
        newScope.launch {
            while (isActive) {
                runRecovering("state tick") { broadcastState() }
                delay(STATE_INTERVAL_MS)
            }
        }
        // A borrowed profile whose session the server refused to refresh.
        newScope.launch {
            tokenManager.temporarySessionExpired.collect { generation ->
                runRecovering("temporary session expiry") { onTemporarySessionExpired(generation) }
            }
        }
    }

    /** Runs [block], logging instead of throwing: a root job's exception would crash the app. */
    private suspend fun runRecovering(what: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.w(TAG, "SiloCast $what failed", t)
        }
    }

    @Synchronized
    fun stop() {
        DiagnosticsCastLogger.event("TV cast receiver stopped")
        advertiser.stop()
        nowPlayingMetadata.track(null)
        val stoppedRun = receiverRun
        pendingLaunch?.let { launch ->
            launch.lookup?.cancel()
            pendingLaunch = null
            // The player can outlive this, as when the activity is made anew. It must not go on waiting for the launch.
            val held = activePlayer?.onScreen.takeIf { launch.isChannel }
            identityCleanupScope.launch(Dispatchers.Main.immediate) { held?.endHeldLaunch(back = true) }
        }
        // A launch navigation has not taken yet belongs to the session being
        // torn down; it must not open when the TV app comes back.
        launchRequestChannel.tryReceive()
        identityEndJob = null
        // Close the sessions directly (not via a goodbye launched on `scope` —
        // the scope we cancel a line later, which would kill the goodbye before
        // it writes). A direct close() sends the FIN; the socket teardown below
        // guarantees the peers disconnect regardless.
        receiverEpoch += 1
        handBack.reset()
        pendingHandoff = null
        issuedIdentity = null
        controllers.values.toList().forEach { it.close() }
        controllers.clear()
        refreshStarting()
        _standbyState.value = null
        runCatching { serverSocket?.close() }
        serverSocket = null
        scope?.cancel()
        scope = null
        // Always scheduled, even with no identity yet: a handoff from the
        // session being torn down can still install or reuse one after this.
        identityCleanupScope.launch {
            // The player's ON_STOP observer runs before this (Activity
            // onStop) and has already queued its final progress report and
            // stopSession, which ride on this temporary identity. Ending it
            // first revokes the session under them (401). The player's
            // unregister path cannot own this: its composition is not
            // disposed until the activity starts again. Wait for the queued
            // teardown (bounded, so the identity is always ended), then end it.
            awaitStopsBeforeLogout()
            // Run guard: only a handoff from a later start() protects the
            // identity, whether it reused this generation or replaced it.
            // Claims from the stopped run's own sessions do not, since
            // nothing else is left to end them.
            identityManager.endIfNotClaimedSince(stoppedRun)
        }
    }

    /** Call while Live TV is open. Close it when it is not. */
    fun registerGuide(): Closeable {
        guideWaits = true
        return Closeable { guideWaits = false }
    }

    /**
     * The guide is next, with nothing over it: the phone's login ends now, unless something plays on it or is on its
     * way. However its last launch ended.
     */
    fun returnGuideToTv() {
        identityManager.activeIdentity?.let { endUnattendedIdentity(it.controllerDeviceId) }
    }

    /**
     * Waits for the stops that ride on the login in use, before that is ended: after it they are refused, and a
     * live session would go on holding its stream. Bounded, so the login is always ended.
     */
    suspend fun awaitStopsBeforeLogout() = coroutineScope {
        launch { withTimeoutOrNull(PLAYBACK_TEARDOWN_TIMEOUT_MS) { awaitPlaybackTeardown() } }
        launch { withTimeoutOrNull(LiveStreamCleanup.LIMIT_MS) { awaitLiveTeardown() } }
        Unit
    }

    /** The incoming title belongs to this launch, even while the previous player is still on screen. */
    @Synchronized
    fun preparingForLaunch(launchId: String?): StandbyState.Preparing? {
        val launch = pendingLaunch?.takeIf { it.id == launchId }
            ?: registeredLaunch?.takeIf { it.id == launchId }
            ?: return null
        return launch.preparing.takeIf { isAdmittedIdentityCurrentLocked(launch) }?.copy(controllerName = launch.controllerName)
    }

    /** Send registration and first frame changes without waiting for the next state tick. */
    @Synchronized
    fun playerStateChanged(launchId: String?) {
        val player = activePlayer ?: return
        if (player.launchId != launchId) return
        scope?.launch {
            if (activePlayer === player) runRecovering("player state") { broadcastState() }
        }
    }

    /**
     * Registers the player on screen. A Live TV channel registers once for as long as it is open, across its
     * programs and a change to another channel ([continueWithLaunch]). [launchId] is the [Launch.id] the player
     * was opened for, if a phone launched it. Navigation already refuses a stale
     * launch; if one goes stale in the moment before its player registers
     * (expired, or its identity changed), nothing is registered and
     * [onStaleLaunch] runs so the screen closes instead of playing on.
     */
    @Synchronized
    fun registerPlayer(
        onScreen: TvSiloCastPlayer,
        launchId: String? = null,
        onStaleLaunch: () -> Unit = {},
    ): Closeable {
        if (launchId != null && !confirmLaunchLocked(launchId)) {
            DiagnosticsCastLogger.warning("TV cast launch expired before its player opened")
            onStaleLaunch()
            return Closeable {}
        }
        DiagnosticsCastLogger.event("TV cast player registered")
        identityEndJob?.cancel()
        identityEndJob = null
        // Only the launched player takes the launch's generation; another
        // player leaves the pending launch to its own player.
        val launched = pendingLaunch?.takeIf { launchId != null && it.id == launchId }
        val identityGeneration = launched?.generation ?: identityManager.activeIdentity?.generationId
        if (launched != null) {
            pendingLaunch = null
            registeredLaunch = launched
        }
        val player = ActivePlayer(
            onScreen = onScreen,
            launchId = launchId,
            identityGeneration = identityGeneration,
        )
        activePlayer = player
        controllers.values.forEach { clearPreparing(it, refresh = false) }
        refreshStarting()
        _standbyState.value = null
        playerStateChanged(launchId)
        advertiser.updatePlaying(true)
        return Closeable {
            synchronized(this) {
                if (activePlayer === player) {
                    DiagnosticsCastLogger.event("TV cast player unregistered")
                    activePlayer = null
                    nowPlayingMetadata.track(null)
                    advertiser.updatePlaying(false)
                    val generation = player.identityGeneration
                    if (generation != null) {
                        // The phone that lent the profile is still here: keep
                        // it so that phone's next title starts without a new
                        // handoff, until it leaves or the TV sits idle.
                        if (isLenderConnected(generation)) {
                            scheduleIdentityEnd(generation, IDENTITY_IDLE_MS)
                        } else {
                            scheduleIdentityEnd(generation, graceMs(), keepIfLenderReturns = true)
                        }
                    }
                    refreshStandbyState()
                }
            }
            // After the slot is cleared: a handoff waiting on this checks it next.
            player.unregistered.complete(Unit)
        }
    }

    /**
     * The channel that is on changes for launch [id], in the player it has. False when [onScreen] is not
     * registered (any more): its registration takes the launch then.
     */
    @Synchronized
    fun continueWithLaunch(onScreen: TvSiloCastPlayer, id: String): Boolean {
        val player = activePlayer?.takeIf { it.onScreen === onScreen } ?: return false
        val launched = pendingLaunch?.takeIf { it.id == id } ?: return true
        pendingLaunch = null
        registeredLaunch = launched
        player.launchId = id
        player.identityGeneration = launched.generation ?: player.identityGeneration
        playerStateChanged(id)
        return true
    }

    /**
     * Launch [id] of a channel came to nothing. Whoever sent it hears why, and a launch still on its way makes
     * room for the next.
     */
    fun channelLaunchFailed(id: String, code: String, message: String) {
        endLaunch(id, back = true) { _ -> SiloCastMessage.Error(SiloCastError(code, message)) }
    }

    /** The viewer left launch [id] before its channel showed a picture, or picked another one. */
    fun channelLaunchCancelled(id: String) = cancelLaunch(id, "Something else was chosen on the TV.", back = false)

    /** The viewer picked a channel on the TV, or a phone stopped what is on: no channel on its way may come after that. */
    fun cancelChannelOnItsWay(): Boolean {
        val id = synchronized(this) { pendingLaunch?.takeIf { it.isChannel }?.id } ?: return false
        channelLaunchCancelled(id)
        return true
    }

    /**
     * Back on the TV. It ends only what a phone starts here: the launch under way, a title until its first picture,
     * and a handoff, which runs from the offer to the launch, shown or not. What is on stays on, or is back, and the
     * phone stays connected. False when no phone starts anything. Then Back is for the screen it was pressed on.
     * Asked before every screen; see [TvLaunchBackKey].
     */
    @Synchronized
    fun backFromLaunch(): Boolean {
        val launch = launchUnderWayLocked() ?: openingTitleLocked()
        val handingOff = handingOffLocked()
        // A phone that changes channel again has both, and follows the newer one.
        handingOff.forEach(::endHandoffLocked)
        if (launch != null) {
            // The next press is not for a title that closes already.
            launch.awaitsPicture = false
            refreshStarting()
            cancelLaunch(launch.id, WENT_BACK_MESSAGE, back = true)
            // A film that a title on its way would replace goes on.
            activePlayer?.takeIf { it.launchId == launch.id || it.onScreen.isChannel }?.onScreen
                ?.let { player -> scope?.launch(Dispatchers.Main.immediate) { player.leaveLaunch() } }
        }
        return launch != null || handingOff.isNotEmpty()
    }

    /** The title of launch [id] has its first picture. From then on Back is for its player. */
    @Synchronized
    fun launchShown(id: String?) {
        registeredLaunch?.takeIf { it.id == id }?.awaitsPicture = false
        refreshStarting()
    }

    /** Back on the standby screen, with nothing starting. */
    fun backOnStandby() {
        // Or else the player has just taken over from the screen that Back was for.
        if (activePlayer == null) disconnectRemoteControl()
    }

    /** Caller holds the receiver lock. A launch that still arrives after it opens nothing. */
    private fun endHandoffLocked(session: ControllerSession) {
        val handoff = session.handoff ?: return
        if (pendingHandoff === handoff) pendingHandoff = null
        handoff.job?.cancel()
        session.readyGeneration = null
        session.ownIdentityApproval = null
        clearPreparing(session)
        scope?.launch { sendHandoffCancel(session, handoff.requestId, SiloCastHandoffCancelReason.ControllerCancelled, WENT_BACK_MESSAGE) }
        scope?.launch {
            // Until then it can still take over the phone's login.
            handoff.job?.join()
            synchronized(this@TvSiloCastReceiver) {
                // A newer offer may go on with that login.
                if (pendingHandoff != null || session.handoff !== handoff || !isIdentityIdle()) return@launch
                identityManager.activeIdentity?.takeIf { it.controllerDeviceId == session.controllerDeviceId }
                    ?.let { scheduleIdentityEnd(it.generationId, delayMs = 0) }
            }
        }
    }

    private fun cancelLaunch(id: String, message: String, back: Boolean) = endLaunch(id, back) { launch ->
        launch.offerRequestId?.let {
            SiloCastMessage.HandoffCancel(SiloCastHandoffCancel(it, SiloCastHandoffCancelReason.ControllerCancelled, message))
        }
    }

    /** [back]: what was on before this launch, and before an earlier one that it replaced, comes back. */
    private fun endLaunch(id: String, back: Boolean, answer: (AdmittedLaunch) -> SiloCastMessage?) = synchronized(this) {
        val launch = pendingLaunch?.takeIf { it.id == id } ?: registeredLaunch?.takeIf { it.id == id } ?: return@synchronized
        val wasPending = launch === pendingLaunch
        clearPendingLaunch(id, dropQueued = true)
        launchEndedLocked(launch, answer(launch), releases = wasPending, back)
    }

    /** Caller holds the receiver lock. [releases]: the player still waits to hear what becomes of it. */
    private fun launchEndedLocked(launch: AdmittedLaunch, answer: SiloCastMessage?, releases: Boolean, back: Boolean) {
        // Its phone asked for another channel meanwhile, and follows only that.
        val sender = controllers[launch.controllerId]?.takeUnless { launch.isReplaced }
        if (sender != null && answer != null) scope?.launch { runCatching { sender.send(answer) } }
        // Its phone may have left meanwhile, and no player gives back what it lent.
        if (activePlayer == null) endUnattendedIdentity(launch.controllerDeviceId)
        val onScreen = activePlayer?.onScreen?.takeIf { releases } ?: return
        scope?.launch(Dispatchers.Main.immediate) { onScreen.endHeldLaunch(back) }
    }

    /** Caller holds the receiver lock. The login it was admitted under is gone. */
    private fun dropStaleLocked(launch: AdmittedLaunch) {
        if (pendingLaunch !== launch) return
        launch.lookup?.cancel()
        pendingLaunch = null
        refreshStandbyState()
        if (!launch.isChannel) return
        launchRequestChannel.tryReceive()
        launchEndedLocked(launch, SiloCastMessage.Error(HandoffRequired), releases = true, back = true)
    }

    /** Waits (bounded) until the server answered the stop of whatever played here before. False when it did not. */
    suspend fun awaitStopped(): Boolean = withTimeoutOrNull(PLAYBACK_TEARDOWN_TIMEOUT_MS) {
        awaitPlaybackTeardown()
        awaitLiveTeardown()
    } != null

    /**
     * An audiobook is on. Phones neither see nor control it, but a channel and a change of login wait for its stop.
     * [stop] leaves its screen, on the main thread. Close this once the server answered.
     */
    @Synchronized
    fun registerBook(stop: () -> Unit): Closeable {
        val registered = Book(stop)
        book = registered
        return Closeable {
            synchronized(this) { if (book === registered) book = null }
            registered.gone.complete(Unit)
        }
    }

    /** Stops the audiobook that is on, if any. False when it goes on. */
    private suspend fun stopBook(): Boolean {
        val playing = synchronized(this) { book } ?: return true
        withContext(Dispatchers.Main.immediate) { playing.stop() }
        return withTimeoutOrNull(PLAYBACK_TEARDOWN_TIMEOUT_MS) { playing.gone.await() } != null
    }

    /**
     * The TV's own Disconnect: the standby screen's button, or Back there.
     * The same hand-back as [returnControlToTv], so a phone still connecting
     * or a title on its way can't bring the standby back either.
     */
    fun disconnectRemoteControl() = returnControlToTv()

    /**
     * The TV takes control back: the viewer left the player with the TV's own
     * remote, or disconnected on the standby screen. Call before the player
     * exits: once its player unregisters, a still-connected phone would put
     * the standby takeover over the screen the viewer returned to. Each phone
     * that put the standby up gets the `close` goodbye and lets go without
     * reconnecting; passive controllers (integrations, silent auto-resume)
     * never did and stay connected. A borrowed profile is handed back once the
     * player's session stop has landed (see [scheduleIdentityEnd]).
     */
    fun returnControlToTv() {
        val closing = synchronized(this) {
            // A title a phone sent just before Back must not open after it; if
            // navigation already took it, confirmLaunch now refuses its player.
            pendingLaunch?.let { clearPendingLaunch(it.id, dropQueued = true) }
            val active = controllers.values.filter { it.didReceiveHello && !it.passive }
            handBack.takeControl(active.mapNotNull { it.controllerDeviceId })
            active.onEach { removeControllerLocked(it) }
        }
        // With the standby screen gone the guide is next, and no phone comes back to this login.
        if (guideWaits) returnGuideToTv()
        if (closing.isNotEmpty()) DiagnosticsCastLogger.event("TV cast control returned to the TV")
        closing.forEach { goodbye(it, SiloCastCloseReason.TvDisconnected) }
        refreshStandbyState()
    }

    internal fun recordPlayerVolume(volume: Double) {
        volumeTracker.recordVolume(volume)
    }

    internal fun recordPlayerMuted(isMuted: Boolean, currentVolume: Double?) {
        volumeTracker.recordMuted(isMuted, currentVolume)
    }

    internal fun retainedPlayerVolume(): Double = volumeTracker.retainedAudibleVolume()

    internal fun resolvePlayerVolume(currentVolume: Double?): SiloCastVolumeState =
        volumeTracker.resolve(currentVolume)

    /** Closes every controller; the epoch bump also stops handshakes in flight. */
    private fun closeAllControllers(reason: String) {
        val closing = synchronized(this) {
            receiverEpoch += 1
            handBack.reset()
            controllers.values.toList().onEach { removeControllerLocked(it) }
        }
        if (closing.isNotEmpty()) DiagnosticsCastLogger.event("TV cast controllers disconnected")
        closing.forEach { goodbye(it, reason) }
        refreshStandbyState()
    }

    /**
     * Removes [session] from the set and lets go of what it owned. Caller
     * holds the receiver lock. Never touches playback, the identity or the
     * other controllers.
     */
    private fun removeControllerLocked(session: ControllerSession) {
        if (controllers[session.id] !== session) return
        controllers.remove(session.id)
        pendingHandoff?.takeIf { it.controllerId == session.id }?.let {
            pendingHandoff = null
            it.job?.cancel()
        }
        // Reuse from here on needs the resume token.
        issuedIdentity?.takeIf { it.connectionId == session.id }?.let {
            issuedIdentity = it.copy(connectionId = null)
        }
    }

    /** Goodbye + teardown off the monitor — a blocking write to a half-open peer must not stall the receiver. */
    private fun goodbye(session: ControllerSession, reason: String?) {
        val owner = scope
        if (owner != null) {
            owner.launch { session.goodbyeAndClose(reason) }
        } else {
            session.close()
        }
    }

    private suspend fun acceptLoop(socket: ServerSocket) {
        while (true) {
            val client = try {
                withContext(Dispatchers.IO) { socket.accept() }
            } catch (_: Throwable) {
                Log.i(TAG, "SiloCast listener stopped")
                return
            }
            val ownerScope = scope ?: run {
                runCatching { client.close() }
                return
            }
            // Read at accept, not when the session coroutine starts, so a
            // hand-back or server switch between the two still turns it away.
            val (epochAtAccept, handBackAtAccept) = synchronized(this) { receiverEpoch to handBack.generation }
            // A new connection never evicts a working controller here:
            // admission decides once its TLS handshake is done.
            ownerScope.launch { runControllerSession(client, epochAtAccept, handBackAtAccept) }
        }
    }

    private suspend fun runControllerSession(client: Socket, epochAtAccept: Long, handBackAtAccept: Long) {
        val tls = try {
            withContext(Dispatchers.IO) { SiloCastTls.accept(client) }
        } catch (t: Throwable) {
            Log.w(TAG, "SiloCast TLS handshake failed", t)
            DiagnosticsCastLogger.warning("TV cast handshake failed")
            runCatching { client.close() }
            return
        }
        val session = ControllerSession(
            id = UUID.randomUUID().toString(),
            socket = client,
            tls = tls,
            json = json,
            handBackAtAccept = handBackAtAccept,
        )
        when (val admitted = admit(session, epochAtAccept)) {
            Admitted.Stale -> {
                session.close()
                return
            }
            Admitted.Refused -> {
                Log.i(TAG, "SiloCast at controller limit; refusing a new controller")
                DiagnosticsCastLogger.warning("TV cast refused a controller at the limit")
                runCatching {
                    withTimeoutOrNull(GOODBYE_TIMEOUT_MS) {
                        session.send(SiloCastMessage.Hello(makeHello()))
                        session.send(
                            SiloCastMessage.Error(
                                SiloCastError(
                                    code = "too_many_controllers",
                                    message = "Too many devices are controlling this TV. Disconnect one and try again.",
                                ),
                            ),
                        )
                        // The peer's features aren't known yet, but every
                        // shipped decoder ignores the `close` payload. Without
                        // the reason, a phone that saw `multi_controller` in the
                        // hello would forget this TV.
                        session.send(SiloCastMessage.Close.withReason(SiloCastCloseReason.TooManyControllers))
                    }
                }
                session.close()
                return
            }
            is Admitted.Registered -> admitted.evicted?.let {
                Log.i(TAG, "SiloCast at controller limit; closing an idle controller")
                goodbye(it, SiloCastCloseReason.TooManyControllers)
            }
        }
        DiagnosticsCastLogger.event("TV cast controller connected")
        try {
            coroutineScope {
                session.job = coroutineContext[Job]

                // TV speaks first with identity only. Playback state is private
                // until the controller's hello has been authorized.
                session.send(SiloCastMessage.Hello(makeHello()))

                // The latest state only: a slow peer never holds up the others,
                // and never receives a stale frame after a newer one.
                // Checked again once the write is admitted: a state read
                // under another profile, or queued before this controller lost
                // access, is dropped instead of sent.
                val stateWriter = launch {
                    var revision = 0L
                    for (published in session.stateUpdates) {
                        val shown = if (session.supports(SiloCastFeature.LiveTv)) published.state else published.withoutChannel
                        val state = shown.copy(
                            contextActions = shown.contextActions.takeIf { session.supports(SiloCastFeature.ContextActions) },
                            revision = if (session.supports(SiloCastFeature.CommandReceipt)) ++revision else null,
                        )
                        session.sendIf(SiloCastMessage.State(state)) {
                            synchronized(this@TvSiloCastReceiver) {
                                session.isAuthorized && identityManager.activeIdentity?.generationId == published.generation
                            }
                        }
                    }
                }
                val heartbeatJob = launch {
                    while (isActive) {
                        delay(HEARTBEAT_INTERVAL_MS)
                        session.missedHeartbeats += 1
                        if (session.missedHeartbeats > MAX_MISSED_HEARTBEATS) {
                            Log.i(TAG, "SiloCast controller heartbeat timed out")
                            DiagnosticsCastLogger.warning("TV cast controller timed out")
                            // No goodbye: the peer stopped answering.
                            session.close()
                            return@launch
                        }
                        session.send(SiloCastMessage.Ping())
                    }
                }
                val authWatchdog = launch {
                    delay(AUTH_GRACE_MS)
                    if (!session.didReceiveHello) {
                        Log.i(TAG, "SiloCast controller never authorized; closing")
                        DiagnosticsCastLogger.warning("TV cast authorization timed out")
                        session.goodbyeAndClose(SiloCastCloseReason.Timeout)
                    }
                }

                readLoop(tls) { message ->
                    handleMessage(session, message)
                }
                stateWriter.cancel()
                heartbeatJob.cancel()
                authWatchdog.cancel()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.w(TAG, "SiloCast controller session ended", t)
        } finally {
            synchronized(this) {
                if (controllers[session.id] === session && !session.passive && !session.peerClosed) {
                    session.controllerDeviceId?.let(handBack::lost)
                }
                removeControllerLocked(session)
            }
            refreshStandbyState()
            session.close()
            // The phone that lent the profile left (disconnected, dropped, was
            // disconnected from the TV, or was replaced). Hand the profile back
            // unless a title is playing on it or on its way to the player, or
            // another connection from that phone is still here; playback
            // outlives a lost socket. A phone that reconnects within the grace
            // keeps it.
            endUnattendedIdentity(session.controllerDeviceId)
        }
    }

    private sealed interface Admitted {
        data object Stale : Admitted

        data object Refused : Admitted

        data class Registered(val evicted: ControllerSession?) : Admitted
    }

    /** Adds [session] to the set if it fits (see [TvSiloCastReceiverPolicy.admission]). */
    @Synchronized
    private fun admit(session: ControllerSession, epochAtAccept: Long): Admitted {
        if (receiverEpoch != epochAtAccept) return Admitted.Stale
        val existing = controllers.values.map { it.summary(isHandingOff = pendingHandoff?.controllerId == it.id) }
        val evicted = when (val admission = TvSiloCastReceiverPolicy.admission(existing)) {
            TvSiloCastReceiverPolicy.Admission.Admit -> null
            is TvSiloCastReceiverPolicy.Admission.AdmitEvicting ->
                controllers[admission.id]?.also { removeControllerLocked(it) }
            TvSiloCastReceiverPolicy.Admission.Refuse -> return Admitted.Refused
        }
        controllerSequence += 1
        session.sequence = controllerSequence
        controllers[session.id] = session
        return Admitted.Registered(evicted)
    }

    /** @return false to end the session's read loop. */
    private suspend fun handleMessage(session: ControllerSession, message: SiloCastMessage): Boolean {
        when (message) {
            is SiloCastMessage.Hello -> return handleHello(session, message.hello)
            is SiloCastMessage.HandoffOffer -> handleOffer(session, message.handoffOffer)
            is SiloCastMessage.HandoffApproved -> {
                // A hint belongs to one connection and request. It can only
                // wake the server poll, never grant readiness itself.
                synchronized(this) {
                    pendingHandoff?.takeIf {
                        it.controllerId == session.id && it.requestId == message.handoffApproved.requestId
                    }?.approvalSignal?.complete(Unit)
                }
            }
            is SiloCastMessage.HandoffCancel -> {
                val cancel = message.handoffCancel
                if (session.offerRequestId != cancel.requestId) return true
                val owned = synchronized(this) {
                    pendingHandoff?.takeIf { it.controllerId == session.id && it.requestId == cancel.requestId }
                        ?.also { pendingHandoff = null }
                }
                owned?.job?.cancel()
                session.readyGeneration = null
                session.ownIdentityApproval = null
                clearPreparing(session)
                // The phone is still here, so a profile it lent stays for its
                // next title, as on tvOS. Make sure the idle limit covers one
                // a cancelled handoff installed without arming it.
                identityManager.activeIdentity
                    ?.takeIf {
                        it.controllerDeviceId == session.controllerDeviceId &&
                            isIdentityIdle() &&
                            identityEndJob?.isActive != true
                    }
                    ?.let { scheduleIdentityEnd(it.generationId, IDENTITY_IDLE_MS) }
            }
            is SiloCastMessage.Launch -> {
                // Admission moves the preparation to the pending launch. On
                // refusal, remove the standby cover without waiting for expiry.
                val preparing = session.preparing
                handleLaunch(session, message.launch.serverId, title = message.launch)
                if (preparing != null) clearPreparing(session, expected = preparing)
            }
            is SiloCastMessage.LaunchChannel -> {
                val preparing = session.preparing
                handleLaunch(session, message.launchChannel.serverId, channel = message.launchChannel)
                if (preparing != null) clearPreparing(session, expected = preparing)
            }
            is SiloCastMessage.Control -> {
                if (!requireAuthorized(session)) return true
                handleControl(session, message.control)
            }
            is SiloCastMessage.Presence -> {
                if (session.didReceiveHello) {
                    session.passive = message.presence.passive
                    refreshStandbyState()
                    // The standby screen goes with it, and under that is the guide.
                    if (session.passive && guideWaits) returnGuideToTv()
                }
            }
            is SiloCastMessage.Ping -> session.send(SiloCastMessage.Pong())
            is SiloCastMessage.Pong -> session.missedHeartbeats = 0
            is SiloCastMessage.Close -> {
                session.peerClosed = true
                return false
            }
            is SiloCastMessage.CommandReceipt,
            is SiloCastMessage.State,
            is SiloCastMessage.Error,
            is SiloCastMessage.HandoffChallenge,
            is SiloCastMessage.HandoffReady,
            -> Unit
        }
        return true
    }

    private suspend fun handleControl(session: ControllerSession, command: SiloCastControlCommand) {
        val id = command.commandId?.takeIf { it.isNotEmpty() && session.supports(SiloCastFeature.CommandReceipt) }
        when (val admission = session.commands.admit(id, nowMs())) {
            CommandLog.Admission.Perform -> Unit
            CommandLog.Admission.Ignored -> return
            is CommandLog.Admission.Replay -> return session.send(SiloCastMessage.CommandReceipt(admission.receipt))
            CommandLog.Admission.UnusableId ->
                return session.send(SiloCastMessage.Error(SiloCastError("command_failed", "The command ID is too long.")))
            CommandLog.Admission.RateLimited -> {
                Log.i(TAG, "SiloCast rate-limiting a controller")
                return session.send(
                    // Not remembered: the phone may send this command again later.
                    if (id != null) SiloCastMessage.CommandReceipt(SiloCastCommandReceipt(id, false, "rate_limited"))
                    else SiloCastMessage.Error(SiloCastError("rate_limited", "Too many commands. Slow down and try again.")),
                )
            }
        }
        val controlsChannel = session.supports(SiloCastFeature.LiveTv) && activePlayer?.onScreen?.isChannel == true
        val code = when {
            command.name !in SiloCastControlCommand.knownNames -> if (id == null && !controlsChannel) return else "command_failed"
            command.name == SiloCastControlCommand.ContextAction && !session.supports(SiloCastFeature.ContextActions) ->
                "command_failed"
            else -> withContext(Dispatchers.Main.immediate) {
                val player = activePlayer?.onScreen?.let { if (session.supports(SiloCastFeature.LiveTv)) it else it.withoutChannel() }
                val isOther = player != null && command.sessionId != null && player.state()?.sessionId != command.sessionId
                // Stop is also for the channel that is still looked up, with nothing on or over what is.
                val cancels = command.name == SiloCastControlCommand.Stop && session.isAuthorized && !isOther &&
                    session.supports(SiloCastFeature.LiveTv) && cancelChannelOnItsWay()
                when {
                    !session.isAuthorized || (player == null && !cancels) -> "player_not_ready"
                    isOther -> "command_failed"
                    player != null && !player.handle(command) -> "command_failed"
                    else -> null
                }
            }
        }
        if (id != null) {
            val receipt = SiloCastCommandReceipt(id, code == null, code)
            session.commands.remember(receipt)
            session.send(SiloCastMessage.CommandReceipt(receipt))
        } else if (code == "player_not_ready") {
            session.send(SiloCastMessage.Error(SiloCastError(code, "The TV player is not ready yet.")))
        } else if (code != null && command.name == SiloCastControlCommand.ContextAction &&
            session.supports(SiloCastFeature.ContextActions)
        ) {
            session.send(SiloCastMessage.Error(SiloCastError(code, "This action is no longer available.")))
        } else if (code != null && controlsChannel) {
            session.send(SiloCastMessage.Error(SiloCastError(code, "The channel can't do that now.")))
        }
        if (code == null) broadcastState()
    }

    private suspend fun handleHello(session: ControllerSession, hello: SiloCastHello): Boolean {
        if (session.didReceiveHello) return true
        // Read first, so even a refusal below can carry a close reason.
        session.features = hello.features.orEmpty().toSet()
        val negotiated = SiloCastProtocol.negotiatedVersion(hello.supportedVersions)
        if (hello.role != SiloCastPeerRole.Phone || negotiated != SiloCastProtocol.version) {
            session.send(
                SiloCastMessage.Error(
                    SiloCastError(
                        code = "version_unsupported",
                        message = "Update Silo on both devices to continue.",
                    ),
                ),
            )
            synchronized(this) { removeControllerLocked(session) }
            session.goodbyeAndClose(SiloCastCloseReason.Unauthorized)
            return false
        }
        // The device's older sockets are ones it has abandoned (a Wi-Fi change,
        // a return from background). A v2 cross-server controller is kept to
        // complete its handoff, so this hello always stays.
        val replaced = synchronized(this) {
            if (controllers[session.id] !== session) return false
            if (handBack.reject(hello.deviceId, hello.passive == true, session.handBackAtAccept)) {
                removeControllerLocked(session)
                return@synchronized null
            }
            session.negotiatedVersion = negotiated
            session.controllerDeviceId = hello.deviceId
            session.controllerDeviceName = hello.deviceName
            session.controllerServerId = hello.serverId
            session.controllerServerIdentity = hello.serverIdentity?.trim()?.takeIf { it.isNotEmpty() }
            session.passive = hello.passive == true
            session.clientKind = hello.clientKind
            session.didReceiveHello = true
            TvSiloCastReceiverPolicy.connectionsReplaced(
                deviceId = hello.deviceId,
                connection = session.id,
                existing = controllers.values.map { it.id to it.controllerDeviceId },
            ).mapNotNull { id -> controllers[id]?.also { removeControllerLocked(it) } }
        }
        if (replaced == null) {
            session.goodbyeAndClose(SiloCastCloseReason.TvDisconnected)
            return false
        }
        replaced.forEach { goodbye(it, SiloCastCloseReason.Replaced) }

        session.isAuthorized = matchesEffectiveServer(session.controllerServerId, session.controllerServerIdentity)
        DiagnosticsCastLogger.event(
            if (session.isAuthorized) "TV cast controller authorized" else "TV cast handoff required",
        )
        refreshStandbyState()
        if (session.isAuthorized) session.offerState(snapshotState())
        return true
    }

    private suspend fun handleOffer(session: ControllerSession, offer: SiloCastHandoffOffer) {
        // A handoff swaps in the phone's profile, and any identity change
        // leaves the Watch Party this TV is in.
        if (inWatchParty()) {
            sendHandoffCancel(
                session,
                offer.requestId,
                SiloCastHandoffCancelReason.WatchPartyActive,
                "Leave the Watch Party on the TV first.",
            )
            return
        }
        val controllerId = session.controllerDeviceId
        if (session.negotiatedVersion != SiloCastProtocol.version || controllerId == null) {
            sendHandoffCancel(
                session,
                offer.requestId,
                SiloCastHandoffCancelReason.VersionUnsupported,
                "Update Silo on both devices to continue.",
            )
            return
        }
        // A launch on its way to the player would land on whatever identity
        // this handoff installs. The phone tries again once the player opens,
        // or the pending launch expires.
        // Whether it is for a channel, which may replace the phone's own, shows at the launch.
        if (synchronized(this) { isHeldOffLocked(session, forChannel = true) }) {
            sendHandoffCancel(session, offer.requestId, SiloCastHandoffCancelReason.LaunchPending, LAUNCH_PENDING_MESSAGE)
            return
        }
        // A handoff stops what is on screen before the swap, so consent is
        // asked here, not at launch, and checked again before the stop.
        titleNeedingConsent(session, offer)?.let { nowPlaying ->
            sendReplaceConfirmationRequired(session, offer.requestId, nowPlaying)
            return
        }

        val pending = PendingHandoff(
            controllerId = session.id,
            requestId = offer.requestId,
            approvalSignal = if (session.supports(SiloCastFeature.HandoffApproved)) CompletableDeferred() else null,
            preparing = StandbyState.Preparing(
                title = offer.title?.trim()?.take(MAX_PREPARING_TITLE_LENGTH)?.ifBlank { null },
                isSwitching = activePlayer != null,
            ),
        )
        val superseded = synchronized(this) {
            if (controllers[session.id] !== session) return
            val previous = pendingHandoff
            pendingHandoff = pending
            session.readyGeneration = null
            session.ownIdentityApproval = null
            session.offerRequestId = offer.requestId
            session.handoff = pending
            clearPreparing(session, refresh = false)
            session.preparing = pending.preparing
            refreshStandbyState()
            previous
        }
        superseded?.let { previous ->
            previous.job?.cancel()
            synchronized(this) { controllers[previous.controllerId] }?.takeIf { it !== session }?.let { other ->
                clearPreparing(other, expected = previous.preparing)
                // Off this read loop: a stalled peer must not hold up the new offer.
                scope?.launch {
                    sendHandoffCancel(
                        other,
                        previous.requestId,
                        SiloCastHandoffCancelReason.Superseded,
                        "${session.controllerDeviceName ?: "Another device"} started playing on this TV.",
                    )
                }
            }
        }

        val allowReuse = synchronized(this) {
            val active = identityManager.activeIdentity
            val issued = issuedIdentity?.takeIf { active != null && it.generation == active.generationId }
            TvSiloCastReceiverPolicy.mayReuseIdentity(
                offerMatchesIdentity = identityManager.matches(offer, controllerId),
                identityConnection = issued?.connectionId,
                connection = session.id,
                issuedResumeToken = issued?.resumeToken,
                offeredResumeToken = offer.resumeToken,
            )
        }
        // A reused identity must survive a pending cleanup. One this offer
        // would replace stays until approval, so its cleanup still runs if the
        // handoff fails; after a replacement it finds a newer generation and
        // does nothing.
        if (allowReuse) {
            synchronized(this) {
                identityEndJob?.cancel()
                identityEndJob = null
            }
        }
        val run = receiverRun
        pending.job = scope?.launch {
            // The generation this attempt's completeHandoff installed, if it got that far.
            var grantedGeneration: String? = null
            try {
                // The hello may have been judged against a phone's identity that
                // is gone now; with none installed, the TV's own server decides.
                if (identityManager.activeIdentity == null) {
                    session.isAuthorized = matchesEffectiveServer(session.controllerServerId, session.controllerServerIdentity)
                    refreshStandbyState()
                }
                ownIdentityReady(session, offer, pending)?.let { ready ->
                    schedulePreparingClear(session, pending.preparing)
                    DiagnosticsCastLogger.event("TV cast handoff skipped on own profile")
                    session.send(SiloCastMessage.HandoffReady(ready))
                    session.offerState(snapshotState())
                    return@launch
                }
                if (!isCurrentHandoff(pending)) return@launch
                var preparedGeneration: String? = null
                val ready = identityManager.prepare(
                    offer = offer,
                    controllerDeviceId = controllerId,
                    controllerDeviceName = session.controllerDeviceName,
                    receiverRun = run,
                    allowReuse = allowReuse,
                    approvalSignal = pending.approvalSignal,
                    beforeActivation = {
                        // Another controller may have started a title while the
                        // server approved this one.
                        titleNeedingConsent(session, offer)?.let { throw ReplaceConfirmationRequired(it) }
                        synchronized(this@TvSiloCastReceiver) {
                            // So may one that was ready first. It is on its way under the login this would take away.
                            if (isHeldOffLocked(session, forChannel = true)) throw LaunchUnderWay()
                            swapping = pending
                            // This phone goes on from its own, and only follows what it asks for next.
                            launchUnderWayLocked()?.isReplaced = true
                            pendingLaunch?.let { clearPendingLaunch(it.id, dropQueued = true) }
                        }
                        stopPlayerBeforeIdentitySwap()
                    },
                    onPrepared = { preparedGeneration = it },
                ) { challenge ->
                    if (!isCurrentHandoff(pending)) throw CancellationException("The handoff was superseded.")
                    session.send(SiloCastMessage.HandoffChallenge(challenge))
                }
                // The phone may launch as soon as it hears that the TV is ready.
                swapEnded(pending)
                if (!finishPendingHandoff(pending)) {
                    // The controller left or was superseded after approval. A
                    // fresh identity nobody can launch under is handed back; a
                    // reused one may still be playing.
                    if (!ready.reused) {
                        preparedGeneration?.let { identityManager.end(it) }
                        refreshAdvertisement()
                        reconcileAuthorization()
                    }
                    return@launch
                }
                completeHandoff(session, checkNotNull(preparedGeneration), ready, pending.preparing) { grantedGeneration = it }
            } catch (e: CancellationException) {
                throw e
            } catch (refusal: ReplaceConfirmationRequired) {
                clearPreparing(session, expected = pending.preparing)
                finishPendingHandoff(pending)
                if (synchronized(this@TvSiloCastReceiver) { controllers[session.id] === session }) {
                    runCatching { sendReplaceConfirmationRequired(session, offer.requestId, refusal.nowPlaying) }
                }
            } catch (_: LaunchUnderWay) {
                clearPreparing(session, expected = pending.preparing)
                if (finishPendingHandoff(pending)) {
                    sendHandoffCancel(session, offer.requestId, SiloCastHandoffCancelReason.LaunchPending, LAUNCH_PENDING_MESSAGE)
                }
            } catch (t: Throwable) {
                val failure = t as? RemotePlaybackHandoffException
                // Types only: a network error's message names the server's address.
                val types = generateSequence(if (failure != null) failure.cause else t) { it.cause }
                    .take(MAX_LOGGED_CAUSES).map { it.javaClass.simpleName }
                DiagnosticsCastLogger.warning(
                    "TV cast handoff failed: " + (listOfNotNull(failure?.logged) + types).joinToString(" < "),
                )
                clearPreparing(session, expected = pending.preparing)
                // Readiness was granted but `handoff_ready` never reached the
                // phone: hand back the generation this attempt granted (a
                // newer handoff from the same phone may own the session's
                // readiness by now), and re-check the controllers it judged.
                val granted = grantedGeneration
                if (granted != null && activePlayer == null) {
                    synchronized(this@TvSiloCastReceiver) {
                        if (session.readyGeneration == granted) session.readyGeneration = null
                    }
                    runRecovering("handoff rollback") {
                        identityManager.end(granted)
                        refreshAdvertisement()
                        reconcileAuthorization()
                    }
                }
                finishPendingHandoff(pending)
                if (synchronized(this@TvSiloCastReceiver) { controllers[session.id] === session }) {
                    sendHandoffCancel(
                        session,
                        offer.requestId,
                        SiloCastHandoffCancelReason.HandoffFailed,
                        failure?.message ?: "Remote playback handoff failed.",
                    )
                }
            } finally {
                swapEnded(pending)
            }
        }
    }

    /** Only the most recent handoff may launch. Caller holds the receiver lock. */
    private fun clearOtherReadiness(session: ControllerSession) {
        controllers.values.filter { it !== session }.forEach {
            it.readyGeneration = null
            it.ownIdentityApproval = null
            clearPreparing(it, refresh = false)
        }
        refreshStandbyState()
    }

    /** Issues the resume token for [generation]. Caller holds the receiver lock. */
    private fun grantReadiness(session: ControllerSession, generation: String): ResumeTokenGrant {
        clearOtherReadiness(session)
        session.readyGeneration = generation
        session.isAuthorized = true
        val token = if (session.supports(SiloCastFeature.ResumeToken)) {
            issuedIdentity?.takeIf { it.generation == generation }?.resumeToken
                ?: TvSiloCastReceiverPolicy.makeResumeToken()
        } else {
            null
        }
        issuedIdentity = IssuedIdentity(generation = generation, connectionId = session.id, resumeToken = token)
        return ResumeTokenGrant(token)
    }

    /** A granted readiness; [token] is null for a controller that can't use one. */
    private data class ResumeTokenGrant(val token: String?)

    private suspend fun completeHandoff(
        session: ControllerSession,
        generation: String,
        ready: SiloCastHandoffReady,
        preparing: StandbyState.Preparing,
        onGranted: (generation: String) -> Unit,
    ) {
        // Readiness is granted only while the generation this offer prepared
        // is still active, under the identity manager's lock: if it was handed
        // back (idle end, expiry, server switch) or replaced in the moment
        // after prepare() returned, the handoff fails and the phone hears it.
        val attempt = currentCoroutineContext()
        val resumeToken = identityManager.whileActive(generation) {
            synchronized(this@TvSiloCastReceiver) {
                // Back on the TV may have ended it.
                attempt.ensureActive()
                grantReadiness(session, generation)
            }
        } ?: throw RemotePlaybackHandoffException("The TV switched to another profile. Try again.")
        onGranted(generation)
        DiagnosticsCastLogger.event("TV cast handoff authorized")
        refreshAdvertisement()
        // A cross-server identity changes the effective server under the
        // other controllers.
        reconcileAuthorization()
        schedulePreparingClear(session, preparing)
        session.send(SiloCastMessage.HandoffReady(ready.copy(resumeToken = resumeToken.token)))
        session.offerState(snapshotState())
        // Replaces the old ready-without-launch timeout: with nothing playing,
        // the profile goes back after the idle limit. A player cancels this
        // when it opens.
        if (activePlayer == null) scheduleIdentityEnd(generation, IDENTITY_IDLE_MS)
    }

    private fun isCurrentHandoff(pending: PendingHandoff): Boolean =
        synchronized(this) { pendingHandoff === pending && controllers.containsKey(pending.controllerId) }

    @Synchronized
    private fun swapEnded(handoff: PendingHandoff) {
        if (swapping === handoff) swapping = null
    }

    /** Clears [pending] if it is still the in-flight handoff; false when it was superseded or its controller left. */
    private fun finishPendingHandoff(pending: PendingHandoff): Boolean = synchronized(this) {
        val current = pendingHandoff === pending && controllers.containsKey(pending.controllerId)
        if (pendingHandoff === pending) pendingHandoff = null
        current
    }

    /** For a [title] or a [channel]. */
    private suspend fun handleLaunch(
        session: ControllerSession,
        serverId: String,
        title: SiloCastLaunchRequest? = null,
        channel: SiloCastChannelLaunchRequest? = null,
    ) {
        if (!requireAuthorized(session)) return
        // A Watch Party player is never silently replaced by a cast.
        activePlayer?.onScreen?.refuseLaunch()?.let { refusal ->
            session.send(SiloCastMessage.Error(SiloCastError(code = "watch_party_active", message = refusal)))
            return
        }
        // In a party lobby no party player is registered yet, but a solo
        // launch would still take the shared player from the room.
        if (inWatchParty()) {
            session.send(
                SiloCastMessage.Error(
                    SiloCastError(code = "watch_party_active", message = "Leave the Watch Party on the TV first."),
                ),
            )
            return
        }
        // A sign-in, profile or borrowed-identity change after this makes the
        // launch stale (see confirmLaunch).
        val identity = settledLaunchIdentity(session)?.takeIf { it.onOwnIdentity || it.borrowed != null }
        if (identity == null) {
            session.send(SiloCastMessage.Error(HandoffRequired))
            return
        }
        val onOwnIdentity = identity.onOwnIdentity
        val borrowed = identity.borrowed
        // The launch names the phone's registry key; the identity learned from
        // its hello lets a same-deployment phone on another address launch.
        val launchIdentity = session.controllerServerIdentity
            ?.takeIf { AndroidServerRegistry.serverIdsMatch(serverId, session.controllerServerId) }
        if (!AndroidServerRegistry.serversMatch(serverId, launchIdentity, identity.serverId, identity.serverIdentity)) {
            session.send(
                SiloCastMessage.Error(
                    SiloCastError(code = "server_mismatch", message = "This TV is connected to a different Silo server."),
                ),
            )
            return
        }
        val generation = if (onOwnIdentity) null else borrowed?.generationId
        val launchOwner = UUID.randomUUID().toString()
        val admitted = AdmittedLaunch(
            launchOwner, generation, identity.revision,
            preparing = session.preparing ?: StandbyState.Preparing(null, isSwitching = activePlayer != null),
            controllerName = session.controllerDeviceName,
            controllerId = session.id,
            controllerDeviceId = session.controllerDeviceId,
            offerRequestId = session.offerRequestId,
            isChannel = channel != null,
        )
        val refusal = synchronized(this) {
            when {
                // The controller left while this was in flight.
                controllers[session.id] !== session -> return
                isHeldOffLocked(session, forChannel = channel != null) || swapping != null ->
                    SiloCastError(code = "launch_pending", message = LAUNCH_PENDING_MESSAGE)
                // The identity changed since the checks above, or its hand-back
                // has committed.
                !isAdmittedIdentityCurrentLocked(admitted) ||
                    (onOwnIdentity && session.ownIdentityApproval == null) ||
                    (!onOwnIdentity && session.readyGeneration != generation) -> HandoffRequired
                else -> {
                    launchUnderWayLocked()?.let {
                        it.isReplaced = true
                        it.lookup?.cancel()
                    }
                    // Navigation may not have taken the one before yet.
                    if (pendingLaunch != null) launchRequestChannel.tryReceive()
                    pendingLaunch = admitted
                    clearPreparing(session, refresh = false)
                    refreshStandbyState()
                    null
                }
            }
        }
        if (refusal != null) {
            if (refusal.code == "handoff_required") session.readyGeneration = null
            session.send(SiloCastMessage.Error(refusal))
            return
        }
        // Off this read loop, which has to go on answering: a channel is looked up, and what plays may have to end.
        scope?.launch {
            runRecovering("launch") {
                val target = title?.let(Launch.Target::Title)
                    ?: channel?.let { Launch.Target.Channel(it, findPlayable(admitted, it.channelId) ?: return@runRecovering) }
                    ?: return@runRecovering
                // One at a time: what plays is stopped once, whatever replaces the launch meanwhile.
                openingLock.withLock { openWhenClear(launchOwner, target) }
            }
        }
        // A launch whose player never opens must not hold off every later
        // handoff.
        scope?.launch {
            delay(PENDING_LAUNCH_TIMEOUT_MS)
            if (channel != null && synchronized(this@TvSiloCastReceiver) { pendingLaunch?.id == launchOwner }) {
                cancelLaunch(launchOwner, "The TV took too long to open the channel.", back = true)
            }
            clearPendingLaunch(launchOwner, dropQueued = true)
        }
        session.readyGeneration = null
        session.ownIdentityApproval = null
    }

    /**
     * Hands launch [id] to navigation. A channel and a title never overlap: the one that plays ends first, and the
     * server has answered its stop, or an account with one stream could not start the other.
     */
    private suspend fun openWhenClear(id: String, target: Launch.Target) {
        if (!confirmLaunch(id)) return
        val opensChannel = target is Launch.Target.Channel
        val playing = activePlayer
        val isClear = when {
            // What played before can have left without the server's answer.
            playing == null -> !opensChannel || (stopBook() && awaitStopped())
            playing.onScreen.isChannel == opensChannel -> true
            else -> stopAndAwait(playing)
        }
        if (!isClear) return channelLaunchFailed(id, "player_not_ready", STILL_PLAYING_MESSAGE)
        val isSent = synchronized(this) {
            if (!confirmLaunchLocked(id)) return
            launchRequestChannel.trySend(Launch(target, id)).isSuccess
        }
        if (!isSent) channelLaunchFailed(id, "launch_failed", "The TV could not open remote playback.")
    }

    /**
     * The channel [admitted] is for, read as the profile it was admitted under. Null ends the launch, and its phone
     * has heard why: a channel nobody can play is refused while what is on goes on.
     */
    private suspend fun findPlayable(admitted: AdmittedLaunch, channelId: String): TvChannel? {
        withContext(Dispatchers.Main.immediate) { activePlayer?.onScreen?.holdLaunch() }
        var station: TvChannel? = null
        coroutineScope {
            val lookup = launch {
                station = withTimeoutOrNull(LOOKUP_LIMIT_MS) { playableChannel(admitted, channelId) }
            }
            admitted.lookup = lookup
            // Another launch, or a choice on the TV, may have ended this one before it could be cancelled.
            if (!confirmLaunch(admitted.id)) lookup.cancel()
        }
        if (!confirmLaunch(admitted.id)) return null
        if (station == null) channelLaunchFailed(admitted.id, SiloCastChannelError.Unavailable, TvSiloCastReceiverPolicy.CHANNEL_UNAVAILABLE_MESSAGE)
        return station
    }

    private suspend fun playableChannel(admitted: AdmittedLaunch, channelId: String): TvChannel? {
        repeat(SETTLE_ATTEMPTS) {
            if (!confirmLaunch(admitted.id)) return null
            val answer = findChannel(channelId)
            // Live TV may still be letting go of the profile before.
            if ((answer as? ApiResult.Error)?.error != "identity_changed") {
                return (answer as? ApiResult.Success)?.data?.takeUnless { it.cannotPlay }
            }
            delay(IDENTITY_SETTLE_MS)
        }
        return null
    }

    /** Stops [player] and waits for the server's answer. False when it, or something else, still plays. */
    private suspend fun stopAndAwait(player: ActivePlayer): Boolean {
        withContext(Dispatchers.Main.immediate) {
            player.onScreen.handle(SiloCastControlCommand(name = SiloCastControlCommand.Stop))
        }
        val tornDown = withTimeoutOrNull(PLAYBACK_TEARDOWN_TIMEOUT_MS) {
            // The exit queues the session stop before the route unregisters.
            player.unregistered.await()
            awaitPlaybackTeardown()
            awaitLiveTeardown()
        } != null
        return tornDown && activePlayer == null
    }

    /**
     * Stops the registered player and waits for its server session to close.
     * An approved handoff runs this just before it installs the phone's
     * identity, including for a title the TV started under its own account:
     * the player's stop rides on the identity it started under, so after the
     * swap it is refused and the session lingers beside the phone's. Runs under
     * the identity manager's lock, which also holds off the stopped player's
     * own identity cleanup until the swap is done.
     */
    private suspend fun stopPlayerBeforeIdentitySwap() {
        // Without a player, a stop can still be on its way.
        val isClear = activePlayer?.let { stopAndAwait(it) } ?: (stopBook() && awaitStopped() && activePlayer == null)
        // The player or its session stop outlived the teardown limit, or
        // something started playing meanwhile; swapping the identity now would
        // strand that session.
        if (!isClear) throw RemotePlaybackHandoffException(STILL_PLAYING_MESSAGE)
    }

    /** The handoff refused just before it would stop what plays; see [titleNeedingConsent]. */
    private class ReplaceConfirmationRequired(val nowPlaying: SiloCastNowPlayingSummary) : Exception()

    /** The handoff refused just before it would take the login from a launch on its way. */
    private class LaunchUnderWay : Exception()

    /**
     * What [offer] would replace without its user's consent, or null when the
     * handoff may go ahead (see [TvSiloCastReceiverPolicy.needsReplaceConfirmation]).
     */
    private suspend fun titleNeedingConsent(session: ControllerSession, offer: SiloCastHandoffOffer): SiloCastNowPlayingSummary? {
        val titleOnScreen = synchronized(this) { activePlayer != null || pendingLaunch != null }
        if (!titleOnScreen || !session.supports(SiloCastFeature.ReplaceConfirmation)) return null
        val nowPlaying = nowPlayingSummary(session)
        val needsConsent = TvSiloCastReceiverPolicy.needsReplaceConfirmation(
            titleOnScreen = true,
            playingUnderOfferedProfile = isPlayingUnderProfile(offer),
            replaceConfirmed = TvSiloCastReceiverPolicy.confirmationCovers(
                onScreenContentId = nowPlaying.contentId,
                replaceConfirmed = offer.replaceConfirmed == true,
                replacingContentId = offer.replacingContentId,
            ),
            controllerCanConfirm = true,
        )
        return nowPlaying.takeIf { needsConsent }
    }

    /**
     * Whether what is on screen plays under the profile [offer] names. The TV
     * plays under the borrowed identity when one is active, else under its own
     * signed-in profile.
     */
    private suspend fun isPlayingUnderProfile(offer: SiloCastHandoffOffer): Boolean {
        identityManager.activeIdentity?.let { identity ->
            return identity.profileId == offer.profileId &&
                RemotePlaybackOwnIdentityPolicy.canBeSameAccount(identity.userId, offer.userId) &&
                AndroidServerRegistry.serversMatch(identity.serverId, identity.serverIdentity, offer.serverId, offer.serverIdentity)
        }
        val server = serverRegistry.activeEntry.value ?: return false
        return tokenManager.getProfileId() == offer.profileId &&
            RemotePlaybackOwnIdentityPolicy.canBeSameAccount(serverRegistry.activeAccount.value?.serverUserId, offer.userId) &&
            AndroidServerRegistry.serversMatch(server.id, server.verifiedServerId, offer.serverId, offer.serverIdentity)
    }

    private suspend fun nowPlayingSummary(session: ControllerSession): SiloCastNowPlayingSummary {
        val (state, channelName) = withContext(Dispatchers.Main.immediate) {
            val onScreen = activePlayer?.onScreen
            // A phone that doesn't know channels is asked about the title that is on, or else the channel by its name.
            val asSeen = if (session.supports(SiloCastFeature.LiveTv)) onScreen else onScreen?.withoutChannel()
            (asSeen ?: onScreen)?.state() to onScreen?.channelName?.takeIf { asSeen == null }
        }
        val identity = identityManager.activeIdentity
        val startedByPhone = identity != null && activePlayer?.identityGeneration == identity.generationId
        return SiloCastNowPlayingSummary(
            // The channel, so that a change of program does not ask again.
            contentId = state?.channel?.id ?: state?.contentId?.takeIf { it.isNotEmpty() },
            title = (channelName ?: state?.title)?.takeIf { it.isNotBlank() } ?: "a title",
            subtitle = state?.subtitle?.takeIf { it.isNotBlank() && channelName == null },
            // Under a borrowed identity only its own name is right; a phone
            // that sent none leaves it null ("Someone"), never the TV's profile.
            profileName = if (identity != null) identity.profileName else ownProfileNameProvider(),
            controllerName = if (startedByPhone) identity?.controllerDeviceName else null,
        )
    }

    private suspend fun sendReplaceConfirmationRequired(
        session: ControllerSession,
        requestId: String,
        nowPlaying: SiloCastNowPlayingSummary,
    ) {
        session.send(
            SiloCastMessage.HandoffCancel(
                SiloCastHandoffCancel(
                    requestId = requestId,
                    reason = SiloCastHandoffCancelReason.ReplaceConfirmationRequired,
                    message = "${nowPlaying.profileName ?: "Someone"} is watching ${nowPlaying.title} on this TV.",
                    nowPlaying = nowPlaying,
                ),
            ),
        )
    }

    private suspend fun sendHandoffCancel(session: ControllerSession, requestId: String, reason: String, message: String) {
        runCatching {
            session.send(SiloCastMessage.HandoffCancel(SiloCastHandoffCancel(requestId = requestId, reason = reason, message = message)))
        }
    }

    private suspend fun requireAuthorized(session: ControllerSession): Boolean {
        if (session.isAuthorized) return true
        session.send(
            SiloCastMessage.Error(
                SiloCastError(code = "unauthorized", message = "Connect with a matching Silo account first."),
            ),
        )
        return false
    }

    /**
     * The server refused to refresh the borrowed profile: everyone watching
     * loses the title, not only the phone that lent it. The overlay is already
     * gone, so the identity ends without a server logout.
     */
    private suspend fun onTemporarySessionExpired(generationId: String) {
        if (identityManager.activeIdentity?.generationId != generationId) return
        DiagnosticsCastLogger.warning("TV cast borrowed profile session expired")
        val error = SiloCastMessage.Error(
            SiloCastError(code = "temporary_session_expired", message = "The phone profile session expired."),
        )
        // Notices are sent after teardown and off this coroutine: a controller
        // that stopped reading must not hold up the stop or the hand-back.
        // They go out only if this expiry ended its own profile, and each is
        // dropped if a new handoff completed before its write.
        val notified = authorizedControllers()
        activePlayer?.takeIf { it.identityGeneration == generationId }?.let { player ->
            withContext(Dispatchers.Main.immediate) {
                player.onScreen.handle(SiloCastControlCommand(name = SiloCastControlCommand.Stop))
            }
        }
        // A handoff that replaced the profile while playback stopped owns the
        // TV now; nobody hears about the old profile.
        if (!identityManager.end(generationId)) return
        refreshAdvertisement()
        reconcileAuthorization()
        notified.forEach { session ->
            scope?.launch {
                runCatching { session.sendIf(error) { identityManager.activeIdentity == null } }
            }
        }
    }

    /**
     * Re-checks every controller against the effective server after the
     * borrowed identity changed (handoff, end, expiry). Readiness survives
     * only for the identity still active.
     */
    private suspend fun reconcileAuthorization() {
        val activeGeneration = identityManager.activeIdentity?.generationId
        val changes = synchronized(this) {
            controllers.values.filter { it.didReceiveHello }.mapNotNull { controller ->
                val wasAuthorized = controller.isAuthorized
                val decision = TvSiloCastReceiverPolicy.reauthorize(
                    wasAuthorized = wasAuthorized,
                    matchesEffectiveServer = matchesEffectiveServer(controller.controllerServerId, controller.controllerServerIdentity),
                    readyGeneration = controller.readyGeneration,
                    activeGeneration = activeGeneration,
                )
                if (decision.clearsReadiness) controller.readyGeneration = null
                if (!decision.isAuthorized || activeGeneration != null) controller.ownIdentityApproval = null
                controller.isAuthorized = decision.isAuthorized
                when {
                    decision.isAuthorized && !wasAuthorized -> controller to true
                    decision.notifyServerMismatch -> controller to false
                    else -> null
                }
            }
        }
        refreshStandbyState()
        if (changes.isEmpty()) return
        val state = snapshotState()
        changes.forEach { (controller, gained) ->
            if (gained) {
                controller.offerState(state)
            } else {
                runCatching {
                    controller.send(
                        SiloCastMessage.Error(
                            SiloCastError(
                                code = "server_mismatch",
                                message = "This TV is now playing from a different Silo server.",
                            ),
                        ),
                    )
                }
            }
        }
    }

    /**
     * Whether a controller's server matches the TV's effective one: the
     * borrowed identity's while one is active, else the TV's own.
     */
    private fun matchesEffectiveServer(serverId: String?, serverIdentity: String?): Boolean {
        val borrowed = identityManager.activeIdentity
        if (borrowed != null) {
            return AndroidServerRegistry.serversMatch(serverId, serverIdentity, borrowed.serverId, borrowed.serverIdentity)
        }
        val own = serverRegistry.activeEntry.value
        return AndroidServerRegistry.serversMatch(
            serverId,
            serverIdentity,
            own?.id ?: serverRegistry.activeServerId.value,
            own?.verifiedServerId,
        )
    }

    private fun authorizedControllers(): List<ControllerSession> =
        synchronized(this) { controllers.values.filter { it.isAuthorized } }

    /**
     * Built once and handed to every authorized controller's latest-state
     * slot. The recipients are chosen after the state is read, so a handoff
     * during the read can't send the new profile's state to a controller it
     * de-authorized.
     */
    private suspend fun broadcastState() {
        if (authorizedControllers().isEmpty()) {
            // Nobody to send artwork to, so stop keeping its URL signed.
            nowPlayingMetadata.track(null)
            return
        }
        val state = snapshotState()
        authorizedControllers().forEach { it.offerState(state) }
    }

    /** The playback state with the profile generation it was read under, checked again at the write. */
    private suspend fun snapshotState(): PublishedState {
        val generation = identityManager.activeIdentity?.generationId
        return withContext(Dispatchers.Main.immediate) {
            val onScreen = activePlayer?.onScreen
            val state = onScreen?.state()
            // Follows the live content ID, so an autoplayed next episode drops
            // the previous title's poster on its first tick.
            nowPlayingMetadata.track(state?.contentId)
            val withoutChannel = onScreen?.withoutChannel()
            PublishedState(
                state = complete(state),
                withoutChannel = complete(if (withoutChannel === onScreen) state else withoutChannel?.state()),
                generation = generation,
            )
        }
    }

    /** What is on, and what a phone without `live_tv_v1` is told of it. */
    private data class PublishedState(
        val state: SiloCastPlaybackState,
        val withoutChannel: SiloCastPlaybackState,
        val generation: String?,
    )

    /**
     * Ends [generationId] after [delayMs]. With [keepIfLenderReturns] (the
     * lending phone left), a phone back by then keeps it under the idle limit
     * instead: a dropped link reconnects within seconds. The end also waits
     * (bounded) for a queued player teardown to finish.
     */
    private fun scheduleIdentityEnd(
        generationId: String,
        delayMs: Long,
        keepIfLenderReturns: Boolean = false,
    ): Unit = synchronized(this) {
        identityEndJob?.cancel()
        val owner = scope ?: return@synchronized
        identityEndJob = owner.launch {
            delay(delayMs)
            // The exited player's final progress report and stopSession ride
            // on this identity; ending it first revokes the session under
            // them (401). Bounded, so the identity is always ended. Before the
            // lender check, so a phone back during the wait keeps it.
            awaitStopsBeforeLogout()
            if (keepIfLenderReturns && isLenderConnected(generationId) && isIdentityIdle()) {
                scheduleIdentityEnd(generationId, IDENTITY_IDLE_MS)
                return@launch
            }
            // Commit under the lock launch admission uses: a launch admitted
            // first keeps the identity (its player schedules the next end);
            // once committed, a later launch is refused.
            val commit = synchronized(this@TvSiloCastReceiver) {
                if (isIdentityIdle()) {
                    endingGenerationId = generationId
                    true
                } else {
                    false
                }
            }
            if (!commit) return@launch
            // Cancellable only while waiting: a new offer may still keep the
            // identity, but once the logout starts it runs to the end, and
            // that offer's prepare() waits for it and takes the full path.
            val ended = try {
                withContext(NonCancellable) {
                    identityManager.end(generationId).also { done ->
                        if (done) {
                            // Only this generation's stale launch: a newer one
                            // admitted meanwhile keeps its protection.
                            synchronized(this@TvSiloCastReceiver) {
                                if (pendingLaunch?.generation == generationId) pendingLaunch = null
                            }
                            refreshAdvertisement()
                            refreshStandbyState()
                        }
                    }
                }
            } finally {
                synchronized(this@TvSiloCastReceiver) {
                    if (endingGenerationId == generationId) endingGenerationId = null
                }
            }
            if (!ended) return@launch
            // A newer offer cancelled this mid-logout and now owns the
            // controllers' authorization; judging them here could drop a phone
            // that is still handing off.
            if (!isActive) return@launch
            // Cross-server controllers stay connected, unauthorized, and can
            // hand off again; same-server ones keep controlling the TV.
            runRecovering("authorization after an identity end") { reconcileAuthorization() }
        }
    }

    /** A phone that reconnects within it keeps its login. The guide doesn't wait for that. */
    private fun graceMs(): Long = if (guideWaits) 0 else IDENTITY_END_GRACE_MS

    /** Hands back the profile [deviceId] lent, unless something plays on it or that phone is still here. */
    private fun endUnattendedIdentity(deviceId: String?) {
        val lent = identityManager.activeIdentity?.takeIf { it.controllerDeviceId == deviceId } ?: return
        if (!isIdentityIdle() || isLenderConnected(lent.generationId)) return
        scheduleIdentityEnd(lent.generationId, graceMs(), keepIfLenderReturns = true)
    }

    /** The launch on its way: to its player, and a channel's until its picture shows or it is refused. */
    private fun launchUnderWayLocked(): AdmittedLaunch? = pendingLaunch
        ?: registeredLaunch?.takeIf { launch -> activePlayer.let { it?.launchId == launch.id && it.onScreen.isLaunching } }

    /** A phone's title that has its player and no picture yet. Back ends it, and it holds nobody off. */
    private fun openingTitleLocked(): AdmittedLaunch? =
        registeredLaunch?.takeIf { it.awaitsPicture && activePlayer?.launchId == it.id }

    /**
     * Only a phone that changes channel again goes before a launch under way: its own, for a channel. It may have
     * connected anew since, which shows only for a phone that says which one it is.
     */
    private fun isHeldOffLocked(session: ControllerSession, forChannel: Boolean): Boolean {
        val launch = launchUnderWayLocked() ?: return false
        val device = launch.controllerDeviceId?.takeIf { it.isNotBlank() }
        val isOwn = if (device != null) device == session.controllerDeviceId else launch.controllerId == session.id
        return !(forChannel && launch.isChannel && isOwn)
    }

    /** No title is playing on, or on its way to, a phone's identity. */
    private fun isIdentityIdle(): Boolean = activePlayer == null && pendingLaunch == null

    /**
     * Whether launch [id] may still open its player: it is the pending launch,
     * or the launch whose player registered last, and the identity it was
     * admitted on is unchanged. Navigation checks this before it opens the
     * player and before it creates the player screen; registration checks it
     * again. A stale launch gives up its place, so the next launch is not
     * refused while it waits out its expiry.
     */
    @Synchronized
    fun confirmLaunch(id: String): Boolean = confirmLaunchLocked(id)

    /** Caller holds the receiver lock. */
    private fun confirmLaunchLocked(id: String): Boolean {
        pendingLaunch?.takeIf { it.id == id }?.let { pending ->
            if (isAdmittedIdentityCurrentLocked(pending)) return true
            dropStaleLocked(pending)
            return false
        }
        registeredLaunch?.takeIf { it.id == id }?.let { registered ->
            if (isAdmittedIdentityCurrentLocked(registered)) return true
            registeredLaunch = null
        }
        return false
    }

    /**
     * Reads the identity [session]'s launch would play on. The barrier holds
     * identity changes off while this runs, so the checks agree with the
     * revision read alongside them: a change already under way is waited out,
     * never half-observed. Null if changes kept landing meanwhile.
     */
    private suspend fun settledLaunchIdentity(session: ControllerSession): LaunchIdentity? {
        repeat(SETTLE_ATTEMPTS) {
            val observed = identityTransitions.generation.value
            identityTransitions.withCurrentGeneration(observed) {
                val revision = synchronized(this@TvSiloCastReceiver) { identityRevision }
                val approval = session.ownIdentityApproval
                val onOwnIdentity = approval != null &&
                    identityManager.activeIdentity == null &&
                    !tokenManager.hasTemporaryScope() &&
                    approval.matches(tokenManager.snapshotCurrentScope(), revision) &&
                    !tokenManager.getAccessToken().isNullOrBlank()
                // activeIdentity is unpublished as soon as an end starts, so a
                // launch never lands on an identity being handed back. Only the
                // controller whose handoff produced it may launch under it.
                val borrowed = identityManager.activeIdentity?.takeIf {
                    TvSiloCastReceiverPolicy.canLaunchBorrowed(session.readyGeneration, it.generationId)
                }
                val own = serverRegistry.activeEntry.value
                LaunchIdentity(
                    revision = revision,
                    onOwnIdentity = onOwnIdentity,
                    borrowed = borrowed,
                    serverId = if (onOwnIdentity) serverRegistry.activeServerId.value else borrowed?.serverId,
                    serverIdentity = if (onOwnIdentity) own?.verifiedServerId else borrowed?.serverIdentity,
                )
            }?.let { return it }
        }
        return null
    }

    /**
     * Caller holds the receiver lock. No sign-in, profile, server or borrowed
     * identity change since [launch] was admitted, and a borrowed identity is
     * not being ended.
     */
    private fun isAdmittedIdentityCurrentLocked(launch: AdmittedLaunch): Boolean {
        if (identityRevision != launch.identityRevision) return false
        val generation = launch.generation ?: return true
        return identityManager.activeIdentity?.generationId == generation && endingGenerationId != generation
    }

    /**
     * Clears the pending launch only if [owner] still holds it. With
     * [dropQueued], also drops its request if navigation has not taken it yet,
     * so an expired launch never opens later under another identity. Admission
     * holds every other launch off while one is pending, so a request still
     * queued is this one.
     */
    private fun clearPendingLaunch(owner: String, dropQueued: Boolean = false) {
        synchronized(this) {
            if (pendingLaunch?.id == owner) {
                pendingLaunch?.lookup?.cancel()
                pendingLaunch = null
                if (dropQueued) launchRequestChannel.tryReceive()
                // A launch whose player never opened: a waiting controller's
                // standby comes back.
                refreshStandbyState()
            }
        }
    }

    /**
     * Whether a connection from the phone that lent [generationId] is here.
     * Keeping the profile alive needs only that; using it needs the issuing
     * connection or its resume token. Over Live TV one that only watches is
     * no reason to: no standby screen covers the guide then.
     */
    private fun isLenderConnected(generationId: String): Boolean {
        val identity = identityManager.activeIdentity ?: return false
        if (identity.generationId != generationId) return false
        return synchronized(this) {
            controllers.values.any {
                it.isAuthorized && it.controllerDeviceId == identity.controllerDeviceId && !(guideWaits && it.passive)
            }
        }
    }

    /**
     * The `handoff_ready` for an offer the TV can play on its own identity
     * (see [RemotePlaybackOwnIdentityPolicy]), or null when the offer needs
     * the full handoff.
     */
    private suspend fun ownIdentityReady(
        session: ControllerSession,
        offer: SiloCastHandoffOffer,
        pending: PendingHandoff,
    ): SiloCastHandoffReady? {
        val observed = identityTransitions.generation.value
        val accepted = identityTransitions.withCurrentGeneration(observed) {
            val server = serverRegistry.activeEntry.value ?: return@withCurrentGeneration false
            val own = tokenManager.snapshotCurrentScope() ?: return@withCurrentGeneration false
            if (own.serverId != server.id || server.id != serverRegistry.activeServerId.value) {
                return@withCurrentGeneration false
            }
            val accepts = RemotePlaybackOwnIdentityPolicy.accepts(
                authorizedAtHello = session.isAuthorized && AndroidServerRegistry.serversMatch(
                    session.controllerServerId, session.controllerServerIdentity, server.id, server.verifiedServerId,
                ),
                holdsTemporaryIdentity = identityManager.activeIdentity != null || tokenManager.hasTemporaryScope(),
                signedIn = !tokenManager.getAccessToken().isNullOrBlank(),
                ownServerId = server.id,
                ownServerIdentity = server.verifiedServerId,
                ownProfileId = own.profileId,
                offerServerId = offer.serverId,
                offerServerIdentity = offer.serverIdentity,
                offerProfileId = offer.profileId,
                ownUserId = serverRegistry.activeAccount.value
                    ?.takeIf { it.localAccountId == own.accountId }?.serverUserId,
                offerUserId = offer.userId,
            )
            if (!accepts) return@withCurrentGeneration false
            synchronized(this@TvSiloCastReceiver) {
                if (!finishPendingHandoff(pending)) throw CancellationException("The handoff was superseded.")
                clearOtherReadiness(session)
                session.ownIdentityApproval = RemotePlaybackOwnIdentityPolicy.Approval(own, identityRevision)
            }
            true
        } ?: throw RemotePlaybackHandoffException("The TV switched to another profile. Try again.")
        if (!accepted) return null
        return SiloCastHandoffReady(
            requestId = offer.requestId,
            serverId = offer.serverId,
            profileId = offer.profileId,
            // Required on the wire, though neither phone reads it. The TV's
            // own sign-in has no session deadline to report, so this uses
            // the same one-day fallback as a handoff whose server omits one.
            sessionExpiresAt = Instant.ofEpochMilli(System.currentTimeMillis() + OWN_IDENTITY_SESSION_MS).toString(),
            reused = true,
        )
    }

    @Synchronized
    private fun schedulePreparingClear(session: ControllerSession, preparing: StandbyState.Preparing) {
        if (session.preparing !== preparing) return
        session.preparingClearJob?.cancel()
        session.preparingClearJob = scope?.launch {
            delay(PREPARING_AFTER_READY_MS)
            clearPreparing(session, expected = preparing)
        }
    }

    @Synchronized
    private fun clearPreparing(
        session: ControllerSession,
        refresh: Boolean = true,
        expected: StandbyState.Preparing? = null,
    ) {
        if (expected != null && session.preparing !== expected) return
        session.preparingClearJob?.cancel()
        session.preparingClearJob = null
        if (session.preparing == null) return
        session.preparing = null
        refreshStarting()
        if (refresh) refreshStandbyState()
    }

    /** Caller holds the receiver lock. */
    private fun refreshStarting() {
        _isStarting.value = pendingLaunch != null || openingTitleLocked() != null || handingOffLocked().isNotEmpty()
    }

    /** The phones between their offer and its launch. Caller holds the receiver lock. */
    private fun handingOffLocked(): List<ControllerSession> =
        controllers.values.filter { it.preparing != null || it.id == pendingHandoff?.controllerId }

    /**
     * The standby screen shows while nothing is on screen and an authorized,
     * non-passive controller waits; it names the newest and counts the rest.
     * A cross-server phone is not authorized until its handoff finishes, but
     * the TV still shows what it is preparing for that phone.
     */
    @Synchronized
    private fun refreshStandbyState() {
        refreshStarting()
        if (activePlayer != null) {
            _standbyState.value = null
            return
        }
        val serverName = identityManager.activeIdentity?.serverName ?: serverRegistry.activeEntry.value?.displayName
        pendingLaunch?.takeIf { isAdmittedIdentityCurrentLocked(it) }?.let { launch ->
            _standbyState.value = StandbyState(launch.controllerName, serverName, launch.preparing)
            return
        }
        val preparing = preparingSessionLocked()
        if (preparing != null) {
            _standbyState.value = StandbyState(
                controllerName = preparing.controllerDeviceName,
                serverName = serverName,
                preparing = preparing.preparing,
            )
            return
        }
        val pick = TvSiloCastReceiverPolicy.standbyPick(controllers.values.map { it.summary(isHandingOff = false) })
        _standbyState.value = pick?.let {
            StandbyState(
                controllerName = controllers[it.controllerId]?.controllerDeviceName,
                serverName = serverName,
                otherControllerCount = it.otherControllerCount,
            )
        }
    }

    /** Whose handoff the standby screen shows. Caller holds the receiver lock. */
    private fun preparingSessionLocked(): ControllerSession? =
        pendingHandoff?.let { controllers[it.controllerId] }?.takeIf { it.preparing != null }
            ?: controllers.values.lastOrNull { it.preparing != null }

    @Synchronized
    private fun refreshAdvertisement() {
        val port = serverSocket?.localPort ?: return
        val remote = identityManager.activeIdentity
        val saved = serverRegistry.activeEntry.value
        advertiser.start(
            port = port,
            serverId = remote?.serverId ?: saved?.id,
            serverName = remote?.serverName ?: saved?.displayName,
            playing = activePlayer != null,
            serverIdentity = advertisedServerIdentity(),
        )
    }

    /** Re-advertises only when the presented identity changed: every registration re-registers with NSD. */
    @Synchronized
    private fun refreshAdvertisedIdentity() {
        val advertised = advertiser.currentAdvertisement()?.third?.get("serverIdentity")
        if (advertised != advertisedServerIdentity()) refreshAdvertisement()
    }

    /** The deployment identity the TV presents: the borrowed identity's while one is active, else its own server's. */
    private fun advertisedServerIdentity(): String? {
        val remote = identityManager.activeIdentity
        return if (remote != null) remote.serverIdentity else serverRegistry.activeEntry.value?.verifiedServerId?.trim()?.ifEmpty { null }
    }

    private suspend fun readLoop(
        tls: SiloCastTlsSession,
        onMessage: suspend (SiloCastMessage) -> Boolean,
    ) {
        val buffer = SiloCastFrameBuffer()
        val chunk = ByteArray(8 * 1024)
        while (true) {
            val read = withContext(Dispatchers.IO) { tls.input.read(chunk) }
            if (read < 0) return
            val payloads = buffer.append(chunk.copyOf(read))
            for (payload in payloads) {
                // A kind added after this build is skipped, not fatal.
                val message = SiloCastMessage.decodeOrNull(json, payload.decodeToString()) ?: continue
                if (!onMessage(message)) return
            }
        }
    }

    private fun makeHello(): SiloCastHello {
        val server = serverRegistry.activeEntry.value
        val remote = identityManager.activeIdentity
        return SiloCastHello(
            role = SiloCastPeerRole.Tv,
            deviceName = deviceNameProvider(),
            deviceId = deviceIdProvider(),
            serverId = remote?.serverId ?: server?.id,
            serverName = remote?.serverName ?: server?.displayName,
            supportedVersions = SiloCastProtocol.supportedVersions,
            serverIdentity = advertisedServerIdentity(),
            features = SiloCastFeature.receiverFeatures,
        )
    }

    private fun complete(state: SiloCastPlaybackState?): SiloCastPlaybackState {
        if (state == null) return idleState()
        val metadata = nowPlayingMetadata.metadata(state.contentId)
        return state.copy(posterUrl = metadata?.posterUrl, overview = metadata?.overview)
    }

    private fun idleState(): SiloCastPlaybackState = SiloCastPlaybackState(
        contentId = null,
        sessionId = null,
        title = "Ready",
        subtitle = null,
        isPlaying = false,
        isLoading = false,
        isBuffering = false,
        currentTime = 0.0,
        duration = 0.0,
        audioTracks = emptyList(),
        subtitleTracks = emptyList(),
        selectedAudioTrackId = null,
        selectedSubtitleTrackId = null,
        qualityOptions = emptyList(),
        activeQualityId = "auto",
        isQualitySwitching = false,
        playbackSpeed = 1.0,
        videoGravity = "fit",
        hdrEnabled = false,
        supportsVideoGravity = false,
        supportsHDRToggle = false,
        volume = 1.0,
        isMuted = false,
        hasNextEpisode = false,
        nextEpisodeTitle = null,
        error = null,
    )

    private class ControllerSession(
        /** Connection id; a device that reconnects gets a new one. */
        val id: String,
        val socket: Socket,
        val tls: SiloCastTlsSession,
        val handBackAtAccept: Long,
        private val json: Json,
    ) {
        val writeMutex = Mutex()

        /** Order of acceptance; lower is older. Set at admission. */
        @Volatile
        var sequence: Long = 0

        @Volatile
        var isAuthorized: Boolean = false

        @Volatile
        var didReceiveHello: Boolean = false

        var peerClosed = false

        @Volatile
        var negotiatedVersion: Int? = null

        @Volatile
        var controllerDeviceId: String? = null

        @Volatile
        var controllerDeviceName: String? = null

        @Volatile
        var controllerServerId: String? = null

        @Volatile
        var controllerServerIdentity: String? = null

        /** [SiloCastFeature] names from the controller's hello. */
        @Volatile
        var features: Set<String> = emptySet()

        /** Watches state only (integration, silent auto-resume); never puts up standby. */
        @Volatile
        var passive: Boolean = false

        @Volatile
        var clientKind: String? = null

        /** Only the latest offer on this connection can still be cancelled. */
        var offerRequestId: String? = null

        /** The latest offer's, also once it is ready. */
        var handoff: PendingHandoff? = null

        /** The borrowed identity generation this controller's handoff produced; a launch needs it active. */
        @Volatile
        var readyGeneration: String? = null

        /** A launch must still have the TV account and profile that accepted this offer. */
        @Volatile
        var ownIdentityApproval: RemotePlaybackOwnIdentityPolicy.Approval? = null

        @Volatile
        var preparing: StandbyState.Preparing? = null

        @Volatile
        var missedHeartbeats: Int = 0

        val commands = CommandLog()

        /** The latest state for this controller's writer; older frames are dropped. */
        val stateUpdates = Channel<PublishedState>(Channel.CONFLATED)
        var job: Job? = null
        var preparingClearJob: Job? = null

        fun supports(feature: String): Boolean = feature in features

        fun summary(isHandingOff: Boolean) = TvSiloCastReceiverPolicy.ControllerSummary(
            id = id,
            sequence = sequence,
            didReceiveHello = didReceiveHello,
            passive = passive,
            isAuthorized = isAuthorized,
            isHandingOff = isHandingOff,
        )

        fun offerState(state: PublishedState) {
            stateUpdates.trySend(state)
        }

        /** Writes [message] only if [admit] still holds once this connection's write lock is taken. */
        suspend fun sendIf(message: SiloCastMessage, admit: () -> Boolean) {
            val frame = SiloCastFrame.encode(
                json.encodeToString(SiloCastMessage.serializer(), message).encodeToByteArray(),
            )
            writeMutex.withLock {
                if (!admit()) return@withLock
                withContext(Dispatchers.IO) {
                    tls.output.write(frame)
                    tls.output.flush()
                }
            }
        }

        suspend fun send(message: SiloCastMessage) {
            val payload = json.encodeToString(SiloCastMessage.serializer(), message).encodeToByteArray()
            val frame = SiloCastFrame.encode(payload)
            writeMutex.withLock {
                withContext(Dispatchers.IO) {
                    tls.output.write(frame)
                    tls.output.flush()
                }
            }
        }

        /**
         * Best-effort `close` goodbye ahead of the FIN, then teardown. The
         * goodbye lets the peer distinguish a deliberate disconnect from a
         * dropped link (Apple auto-reconnects on bare EOF); a peer that lists
         * `close_reason` also learns why. The write goes through the same mutex
         * as every other frame so a mid-flight state push can't interleave
         * with it; the whole thing runs suspending so callers holding the
         * receiver monitor don't block on a dead peer's TCP buffers.
         */
        suspend fun goodbyeAndClose(reason: String? = null) {
            runCatching {
                kotlinx.coroutines.withTimeout(GOODBYE_TIMEOUT_MS) {
                    send(SiloCastMessage.Close.withReason(reason?.takeIf { supports(SiloCastFeature.CloseReason) }))
                }
            }
            close()
        }

        fun close() {
            preparingClearJob?.cancel()
            stateUpdates.close()
            tls.close()
            runCatching { socket.close() }
            job?.cancel()
        }
    }

    /** The one in-flight handoff and the controller that offered it. */
    private class PendingHandoff(
        val controllerId: String,
        val requestId: String,
        val approvalSignal: CompletableDeferred<Unit>?,
        val preparing: StandbyState.Preparing,
    ) {
        @Volatile
        var job: Job? = null
    }

    /** Who may reuse borrowed identity [generation] without a new approval. */
    private data class IssuedIdentity(val generation: String, val connectionId: String?, val resumeToken: String?)

    /** A phone's launch on its way to the player, with the [id] it was admitted under. */
    data class Launch(val target: Target, val id: String) {
        sealed interface Target {
            data class Title(val request: SiloCastLaunchRequest) : Target
            data class Channel(val request: SiloCastChannelLaunchRequest, val station: TvChannel) : Target
        }
    }

    /**
     * A launch as admitted: the phone's borrowed identity [generation] (null on
     * the TV's own identity) and the receiver's [identityRevision] then.
     */
    private data class AdmittedLaunch(
        val id: String,
        val generation: String?,
        val identityRevision: Long,
        val preparing: StandbyState.Preparing,
        val controllerName: String?,
        val controllerId: String,
        val controllerDeviceId: String?,
        /** The offer before it, by which its phone knows a cancel. */
        val offerRequestId: String?,
        val isChannel: Boolean,
    ) {
        /** Guarded by the receiver lock. */
        var isReplaced = false

        /** A title without its first picture. A channel's player knows that by itself. Guarded by the receiver lock. */
        var awaitsPicture = !isChannel

        /** Reads the channel. Cancelled when the launch ends before that. */
        @Volatile
        var lookup: Job? = null
    }

    private class Book(val stop: () -> Unit) {
        val gone = CompletableDeferred<Unit>()
    }

    /** What a launch would play on: the TV's own profile or a [borrowed] one, as of [revision]. */
    private data class LaunchIdentity(
        val revision: Long,
        val onOwnIdentity: Boolean,
        val borrowed: RemotePlaybackIdentityManager.ActiveIdentity?,
        val serverId: String?,
        val serverIdentity: String?,
    )

    private class ActivePlayer(
        val onScreen: TvSiloCastPlayer,
        // A channel takes the next launch without registering again.
        @Volatile var launchId: String?,
        @Volatile var identityGeneration: String?,
    ) {
        val unregistered: CompletableDeferred<Unit> = CompletableDeferred()
    }

    private companion object {
        const val TAG = "TvSiloCastReceiver"

        // Apple TVControlReceiver constants — keep in lockstep.
        const val STATE_INTERVAL_MS = 500L
        const val HEARTBEAT_INTERVAL_MS = 3_000L
        const val MAX_MISSED_HEARTBEATS = 3
        const val AUTH_GRACE_MS = 5_000L
        const val GOODBYE_TIMEOUT_MS = 1_000L
        const val IDENTITY_END_GRACE_MS = 2_000L
        const val PLAYBACK_TEARDOWN_TIMEOUT_MS = 15_000L
        const val PENDING_LAUNCH_TIMEOUT_MS = 30_000L
        // Identity changes rarely land back to back; past this, refuse the launch.
        const val SETTLE_ATTEMPTS = 3
        const val IDENTITY_SETTLE_MS = 300L
        const val LOOKUP_LIMIT_MS = 15_000L
        val HandoffRequired = SiloCastError(code = "handoff_required", message = "Prepare the phone profile before playing.")
        const val STILL_PLAYING_MESSAGE = "The TV is still playing. Try again."
        const val LAUNCH_PENDING_MESSAGE = "The TV is still starting the last title. Try again in a moment."
        const val WENT_BACK_MESSAGE = "The viewer went back on the TV."
        const val IDENTITY_IDLE_MS = 10 * 60_000L
        const val PREPARING_AFTER_READY_MS = 20_000L
        const val OWN_IDENTITY_SESSION_MS = 24 * 60 * 60 * 1_000L
        const val MAX_LOGGED_CAUSES = 5
        const val MAX_PREPARING_TITLE_LENGTH = 120
    }
}
