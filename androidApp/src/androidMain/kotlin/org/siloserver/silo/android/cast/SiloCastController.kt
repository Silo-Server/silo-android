package org.siloserver.silo.android.cast

import android.util.Log
import androidx.annotation.StringRes
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import org.siloserver.silo.cast.SiloCastChannelError
import org.siloserver.silo.cast.SiloCastChannelLaunchRequest
import org.siloserver.silo.cast.SiloCastCloseReason
import org.siloserver.silo.cast.SiloCastContextAction
import org.siloserver.silo.cast.SiloCastControlCommand
import org.siloserver.silo.cast.SiloCastFeature
import org.siloserver.silo.cast.SiloCastHandoffCancelReason
import org.siloserver.silo.cast.SiloCastHello
import org.siloserver.silo.cast.SiloCastHandoffApproved
import org.siloserver.silo.cast.SiloCastHandoffCancel
import org.siloserver.silo.cast.SiloCastHandoffChallenge
import org.siloserver.silo.cast.SiloCastHandoffOffer
import org.siloserver.silo.cast.SiloCastHandoffReady
import org.siloserver.silo.cast.SiloCastLaunchRequest
import org.siloserver.silo.cast.SiloCastMessage
import org.siloserver.silo.cast.SiloCastNowPlayingSummary
import org.siloserver.silo.cast.SiloCastPeerRole
import org.siloserver.silo.cast.SiloCastPlaybackClock
import org.siloserver.silo.cast.SiloCastPlaybackRequest
import org.siloserver.silo.cast.SiloCastPlaybackState
import org.siloserver.silo.cast.SiloCastPresence
import org.siloserver.silo.cast.SiloCastProtocol
import org.siloserver.silo.common.cast.SiloCastDialer
import org.siloserver.silo.common.cast.SiloCastNsdBrowser
import org.siloserver.silo.common.cast.SiloCastPairingLink
import org.siloserver.silo.common.cast.SiloCastPairingRefusedException
import org.siloserver.silo.common.cast.SiloCastTarget
import org.siloserver.silo.common.cast.SiloCastTransport
import org.siloserver.silo.common.cast.singleNamed
import org.siloserver.silo.common.lan.SiloCastConnection
import org.siloserver.silo.common.lan.SiloCastSealed
import org.siloserver.silo.model.livetv.TvChannel
import org.siloserver.silo.network.AndroidServerRegistry
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.isTimeout
import org.siloserver.silo.model.catalog.ItemDetail
import org.siloserver.silo.model.server.ServerEntry
import org.siloserver.silo.network.api.DeviceLoginApi
import org.siloserver.silo.network.apiv2.RemoteDevice
import org.siloserver.silo.repository.CatalogRepository
import org.siloserver.silo.repository.ServerIdentityRepository
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.remote.RemoteDevices
import org.siloserver.silo.common.remote.RemoteMove

data class SiloCastControllerState(
    val targets: List<SiloCastTarget> = emptyList(),
    val connectedTarget: SiloCastTarget? = null,
    val playbackState: SiloCastPlaybackState? = null,
    val isConnecting: Boolean = false,
    /** Which target a connect attempt is aimed at — [connectedTarget] stays
     *  null until the hello is on the wire, so the picker's per-row spinner
     *  needs its own field. */
    val connectingDeviceId: String? = null,
    /** The TV the viewer chose, until it is connected or can't be. */
    val chosenDeviceId: String? = null,
    /** Transport dropped and the controller is retrying with backoff. The
     *  target/playback fields stay populated so the UI shows continuity
     *  ("Reconnecting… to <TV>") instead of vanishing and popping back. */
    val isReconnecting: Boolean = false,
    /** A silent foreground re-attach probe is in flight or unconfirmed —
     *  the mini bar stays hidden until the TV confirms it is playing. */
    val isAutoResuming: Boolean = false,
    /** A Play sent to the TV, from the tap until the TV reports that title.
     *  The TV keeps pushing idle state (or the outgoing title's state) until
     *  its player registers, so without this the remote would show "Pick
     *  something from your library…" right after the user picked something. */
    val launch: SiloCastPendingLaunch? = null,
    /** A launch waiting for the user to agree to replace what the TV plays. */
    val pendingReplace: SiloCastPendingReplace? = null,
    /** The connected TV can only mute ([SiloCastFeature.VolumeMuteOnly], Roku). */
    val volumeMuteOnly: Boolean = false,
    /** The connected TV cannot change speed ([SiloCastFeature.NoPlaybackSpeed], Roku). */
    val noPlaybackSpeed: Boolean = false,
    /** The connected TV plays Live TV channels from here ([SiloCastFeature.LiveTv]). Null until it said so on this connection. */
    val playsChannels: Boolean? = null,
    val error: SiloCastText? = null,
    val isPlaying: Boolean = playbackState?.isPlaying == true,
) {
    val supportsPlaybackSpeed: Boolean
        get() = !noPlaybackSpeed && playbackState?.contentId != null && playbackState.supportsPlaybackSpeed != false

    // An unconfirmed passive attachment must never intercept a Play meant for this phone.
    val destination: SiloCastTarget? get() = connectedTarget?.takeUnless { isAutoResuming }
    val isConnected: Boolean get() = destination != null && !isReconnecting
    val hasActiveSession: Boolean get() = destination != null

    /** The TV that what the viewer picks is for, also while it still connects. */
    val chosenTv: String? get() = chosenDeviceId ?: destination?.deviceId

    /** The TV that plays [contentId] now. Its page leads to the Remote then, and does not offer to resume it. */
    fun playing(contentId: String?): SiloCastTarget? =
        destination?.takeIf {
            contentId != null && launch == null && playbackState?.contentId == contentId && playbackState.channel == null
        }

    /** The channel on the TV, or on its way there. */
    val channelId: String? get() = launch?.let { it.channel?.channel?.id } ?: playbackState?.channel?.id?.takeIf { launch == null }
}

data class SiloCastPendingLaunch(
    /** Blank for a channel, and for a next episode until the TV names it. */
    val contentId: String,
    /** The launch frame is on the wire; only the TV's state after that counts. */
    val isSent: Boolean = false,
    /** What the TV reported playing when the launch went out; its state does not end the launch. */
    val replacingContentId: String? = null,
    val targetName: String? = null,
    val title: String? = null,
    val isNextEpisode: Boolean = false,
    val replacingSessionId: String? = null,
    val replacingError: String? = null,
    val sawLoading: Boolean = false,
    /** Set for a channel, which the TV confirms by the request and not by what is on it. */
    val channel: SiloCastPlay.Channel? = null,
    val id: String = UUID.randomUUID().toString(),
) {
    val isSwitching: Boolean get() = !replacingContentId.isNullOrBlank()

    /** A stale tick, including one for a title we are restarting, cannot confirm a launch. */
    internal fun reconcile(next: SiloCastPlaybackState): SiloCastPendingLaunch? {
        if (!isSent) return this
        if (channel != null) {
            if (next.channel?.requestId != channel.requestId) return this
            if (next.error.isNullOrBlank() && next.isLoading) return copy(sawLoading = true)
            return null
        }
        // A scheduled channel can be showing the very title.
        if (next.channel != null) return this
        // Handoff can echo the mounted player's failure before a retry starts.
        if (!sawLoading && next.contentId == replacingContentId && next.sessionId == replacingSessionId &&
            !next.error.isNullOrBlank() && next.error == replacingError
        ) return this
        // Next can fail before the TV has a new item id to publish.
        if (isNextEpisode && contentId.isBlank() && !next.error.isNullOrBlank()) return null
        val incoming = next.contentId?.takeIf { it.isNotBlank() } ?: return this
        if (isNextEpisode && contentId.isBlank()) {
            if (incoming == replacingContentId) return this
        } else if (incoming != contentId) return this
        if (!next.error.isNullOrBlank()) return null
        if (next.isLoading || next.isBuffering) {
            return copy(
                contentId = incoming,
                title = title ?: next.title.takeIf { it.isNotBlank() && it != "Loading" && it != "Ready" },
                sawLoading = true,
            )
        }
        val newSession = next.sessionId != null && next.sessionId != replacingSessionId
        if (incoming == replacingContentId && !sawLoading && !newSession) return this
        return null
    }
}

/** Haptic moments of a Play sent to a TV, mirroring silo-apple's remote. */
enum class SiloCastLaunchFeedback { Sent, Started, Failed }

/**
 * Phone-side SiloCast controller. Wire-compatible with silo-apple's
 * SiloControlClient/TVControlReceiver: TLS-PSK transport to Apple TV and
 * Android TV, plain TCP or `sealed` to a Roku ([SiloCastDialer]; silo-roku
 * `docs/silocontrol.md`), a `hello` carrying role=phone and the active serverId (the receiver
 * authorizes only a matching server), pong replies to receiver pings, and a
 * `close` goodbye on deliberate disconnect so the receiver doesn't treat it
 * as a dropped link.
 *
 * Session-lifecycle behavior mirrors the Apple client:
 * - heartbeat ping every 3 s; liveness resets only on `pong`, and 3 missed
 *   beats tear the transport down (a half-open socket can't stay pinned);
 * - a dropped transport auto-reconnects to the same target with 1–4 s
 *   backoff (5 attempts) while the UI shows "Reconnecting…";
 * - a deliberate close never reconnects. A TV that keeps several controllers
 *   says why it closed, and only a Disconnect on the TV forgets the persisted
 *   target; an older TV's close always forgets it;
 * - on app foreground with no session, the last-controlled TV is silently
 *   re-attached *only* while its Bonjour `playing` flag is set; idle TVs
 *   are never touched (a bare connection flips them into standby takeover).
 */
class SiloCastController(
    private val browser: SiloCastNsdBrowser,
    private val serverRegistry: ServerRegistry,
    private val tokenManager: TokenManager,
    private val deviceLoginApi: DeviceLoginApi,
    private val catalogRepository: CatalogRepository,
    private val lastTargetStore: SiloCastLastTargetStore,
    private val deviceNameProvider: () -> String,
    private val deviceIdProvider: () -> String,
    /** Display name of [profileId] when it is the active profile; null otherwise. */
    private val profileNameProvider: (profileId: String) -> String? = { null },
    private val serverIdentities: ServerIdentityRepository? = null,
    /** Rokus added by pairing link or address, with their pairing keys. */
    private val rokuStore: SiloCastRokuStore? = null,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val json = Json {
        encodeDefaults = false
        ignoreUnknownKeys = true
    }
    private val sendMutex = Mutex()
    private val controlCommands = Channel<QueuedControlCommand>(Channel.UNLIMITED)

    /**
     * Immutable identity for the socket that may receive queued controls.
     * Capturing its connection means an old command can never fall through
     * to a replacement TV, even if that replacement connects while the FIFO is
     * draining. [target] is what was dialled, and says whether the viewer
     * had picked it.
     */
    private class ControlTransport(val connection: SiloCastConnection, val target: SiloCastTarget) {
        /** When the TV said a hello this phone understands. */
        @Volatile
        var greetedAtMs: Long? = null
    }

    private data class QueuedControlCommand(
        val command: SiloCastControlCommand,
        val transport: ControlTransport,
        val launchId: String? = null,
    )

    @Volatile
    private var controlTransport: ControlTransport? = null

    // Serializes ensureConnected/closeConnection: rapid taps on different
    // targets otherwise interleave connect/teardown across IO coroutines and
    // tear the session vars.
    private val connectionMutex = Mutex()
    // A handoff mutates connection-level request state. Newest launch wins,
    // while this mutex lets the cancelled launch finish its HandoffCancel
    // cleanup before its replacement begins.
    private val launchMutex = Mutex()
    private val launchJobLock = Any()
    private var launchJob: Job? = null
    // Guards [disconnects] with the saved target, so a disconnect and a
    // connection attempt finishing at the same moment cannot interleave.
    private val lastTargetLock = Any()
    private var disconnects = 0
    private val clock = SiloCastPlaybackClock()
    private val volumeStateLock = Any()
    private val volumeReconciler = RemoteVolumeReconciler()
    // Only the latest command for each control can reverse that control's feedback.
    private data class PendingReceipt(val id: String, val launchId: String?, val action: String?)
    private val pendingReceipts = mutableMapOf<String, PendingReceipt>()
    private val intentGeneration = AtomicLong()

    /** Counts what the viewer does with the TV as a whole: a pick, Stop, another TV. */
    private val picks = AtomicLong()
    private var lastReported: SiloCastPlaybackState? = null
    /** What this TV last played, kept after it stops so that [follow] can recognise the title that left. */
    @Volatile
    private var lastPlayed: SiloCastPlaybackState? = null
    private val feedback = RemoteControlFeedback()

    private val _state = MutableStateFlow(SiloCastControllerState())
    val state: StateFlow<SiloCastControllerState> = _state.asStateFlow()

    private val _launchFeedback = MutableSharedFlow<SiloCastLaunchFeedback>(
        extraBufferCapacity = 4,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val launchFeedback: SharedFlow<SiloCastLaunchFeedback> = _launchFeedback.asSharedFlow()

    private val _endedByTv = MutableSharedFlow<SiloCastText>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /**
     * The TV ended the session for good, with a close that forgets it: its
     * viewer took control back with the TV remote or pressed Disconnect
     * Remote, or an older TV let go. Not a timeout the phone reconnects from,
     * and not a close that keeps the TV (full, refused, an unused profile
     * handed back), which leaves the remote up on the TV's error. Carries a
     * short notice for the phone to show; the remote screen closes on it.
     */
    val endedByTv: SharedFlow<SiloCastText> = _endedByTv.asSharedFlow()

    @Volatile
    private var session: SiloCastConnection? = null
    private var readJob: Job? = null
    private var heartbeatJob: Job? = null
    private var reconnectJob: Job? = null
    @Volatile
    private var autoResumeJob: Job? = null

    @Volatile
    private var missedHeartbeats = 0

    /** Since a connection last held, or the viewer asked for one. */
    @Volatile
    private var reconnectAttempts = 0

    /** The error text of the last message the TV sent, if it was an error. */
    @Volatile
    private var lastMessageError: String? = null

    // The read loop's finally block decides between reconnect and teardown;
    // set before any deliberate close (ours or the TV's) so an intentional
    // goodbye is never mistaken for a dropped link.
    @Volatile
    private var suppressReconnect = false

    // A silently auto-resumed session the user never engaged with. Holding
    // one open against an idle TV would flip the TV into the standby
    // takeover screen, so it lets go quietly instead.
    @Volatile
    private var sessionIsAutoResumed = false

    // This connection's hello told the TV it is passive, and no `presence`
    // has changed that since.
    @Volatile
    private var sessionPassive = false

    // The TV's hello features for the current connection; empty until it arrives.
    @Volatile
    private var tvFeatures: Set<String> = emptySet()

    private val resumeTokens = SiloCastResumeTokens(AndroidServerRegistry::serverIdsMatch)

    /** A Play of [owner]'s that its TV does not have yet. */
    private class WaitingPlay(
        val target: SiloCastTarget,
        val play: SiloCastPlay,
        val consent: SiloCastReplaceConsent?,
        val owner: Deferred<AuthScopeSnapshot?>,
    ) {
        val channel get() = play as? SiloCastPlay.Channel

        /** [connect] sends it over the connection it makes. What ends on the one before does not end the Play. */
        @Volatile
        var goesAlong = false
    }

    private val waitingPlay = AtomicReference<WaitingPlay?>()

    /**
     * End the channel this phone plays, if any, and return once the server answered: an account may have one
     * stream only, and the TV is about to ask for it for the channel given. They throw when the server did not answer.
     */
    val freeStreamHere: MutableSet<suspend (SiloCastPlay.Channel) -> Unit> = CopyOnWriteArraySet()

    /** Until then a report from the TV does not clear the error. */
    @Volatile
    private var errorStaysUntilMs = 0L

    @Volatile
    private var heldErrorJob: Job? = null

    @Volatile
    private var remoteScreenVisible = false

    @Volatile
    private var appInForeground = false

    private var negotiatedVersion = CompletableDeferred<Int>()
    @Volatile
    private var pendingHandoff: PendingHandoff? = null

    /** The last offer and the launch it was for. The TV can take it back after it was ready. */
    @Volatile
    private var lastOffer: Pair<String, String>? = null

    /** The TV took an offer back whose launch was on its way already. It answers that one too, until the next is sent. */
    @Volatile
    private var answersCancelledLaunch = false

    /**
     * [rokuStore]'s records, read once here (one small value from the
     * already-open encrypted preferences) so a dial never races the load,
     * and kept current as Rokus are added.
     */
    private val rememberedRokus = MutableStateFlow(rokuStore?.let { runCatching { it.all() }.getOrNull() }.orEmpty())

    // Held while changing [rememberedRokus] and queueing the same change for
    // [rokuWriter], so the store sees changes in the order memory did.
    private val rokuLock = Any()
    private val rokuWriter = rokuStore?.let { store ->
        SiloCastRokuWriter(store, scope) { Log.w(TAG, "Could not update the saved Rokus: ${it.message}") }
    }

    init {
        scope.launch {
            combine(browser.targets, rememberedRokus, SiloCastRememberedRoku::merge).collect { targets ->
                _state.update { it.copy(targets = targets) }
            }
        }
        // One writer preserves absolute-command order during rapid hardware
        // volume presses without ever performing socket I/O on the UI thread.
        scope.launch {
            for (queued in controlCommands) {
                // Target switches invalidate the token before closing the old
                // stream. Drop its backlog instead of applying it to the new TV.
                if (controlTransport !== queued.transport) continue
                runCatching { sendControl(queued) }
                    .onFailure { error ->
                        if (controlTransport !== queued.transport) return@onFailure
                        if (queued.launchId != null) failLaunch(error.castTextOrNull(), queued.launchId)
                        else _state.update { it.copy(error = error.castTextOrNull()) }
                    }
            }
        }
    }

    fun startBrowsing() {
        learnActiveServerIdentity()
        browser.start()
    }

    /** The server whose identity lookup is running or has succeeded. */
    @Volatile
    private var identityLookupServerId: String? = null

    /**
     * A server signed in before the identity contract has no verified
     * identity, so the picker can't recognise a TV that advertises another of
     * its addresses, and hello and the offer can't name it. Learn it, as
     * silo-apple does on the server's next activation; a lookup that fails
     * is tried again on the next browse.
     */
    private fun learnActiveServerIdentity() {
        val identities = serverIdentities ?: return
        val entry = serverRegistry.activeEntry.value ?: return
        if (entry.deploymentIdentity != null || identityLookupServerId == entry.id) return
        identityLookupServerId = entry.id
        scope.launch {
            val identity = runCatching { identities.identityOf(entry) }.getOrNull()
            if (identity == null && identityLookupServerId == entry.id) identityLookupServerId = null
        }
    }

    fun stopBrowsing() {
        browser.stop()
    }

    /**
     * Remembers the Roku a `silo://cast` pairing link names, with its pairing
     * key at level `sealed`. Null when [text] is not a valid link.
     */
    fun addPairingLink(text: String): SiloCastTarget? {
        val link = SiloCastPairingLink.parse(text) ?: return null
        rememberRoku(SiloCastRememberedRoku.from(link))
        return link.target
    }

    private fun rememberRoku(roku: SiloCastRememberedRoku) {
        synchronized(rokuLock) {
            rememberedRokus.update { current -> current.filterNot { it.deviceId == roku.deviceId } + roku }
            rokuWriter?.remember(roku)
        }
    }

    /** A Roku added by pairing link or address, which [forgetRoku] can remove. */
    fun isRememberedRoku(deviceId: String): Boolean = rememberedRokus.value.any { it.deviceId == deviceId }

    /** Forgets a Roku added by pairing link or address, with its pairing key. */
    fun forgetRoku(deviceId: String) {
        synchronized(rokuLock) {
            rememberedRokus.update { current -> current.filterNot { it.deviceId == deviceId } }
            rokuWriter?.forget(deviceId)
        }
        if (lastTargetStore.load()?.deviceId == deviceId) lastTargetStore.clear()
    }

    /** A sealed Roku this phone has no matching pairing key for: the user has to scan its code first. */
    fun needsPairing(target: SiloCastTarget): Boolean =
        target.transport == SiloCastTransport.Sealed && pairingProblem(target) != null

    /**
     * The remembered Roku when DNS-SD has not found it, so the picker can say
     * "Open Silo on your Roku". Rokus cannot be launched from a phone.
     */
    fun missingRememberedRoku(): SiloCastPersistedTarget? {
        val remembered = lastTargetStore.load()?.takeIf { it.isRoku } ?: return null
        return remembered.takeIf { _state.value.targets.none { it.deviceId == remembered.deviceId } }
    }

    /** The viewer picked [target] to play [play]. */
    fun launchOnTarget(target: SiloCastTarget, play: SiloCastPlay) {
        launch(target.copy(isPicked = true), play, isPick = true)
    }

    private fun launch(
        target: SiloCastTarget,
        play: SiloCastPlay,
        replaceConsent: SiloCastReplaceConsent? = null,
        isPick: Boolean = false,
        /** Who pressed Play, if that was earlier. */
        owner: Deferred<AuthScopeSnapshot?>? = null,
    ) {
        val generation = intentGeneration.incrementAndGet()
        picks.incrementAndGet()
        cancelAutoResumeProbe()
        val previousItem = _state.value.takeIf { it.connectedTarget?.deviceId == target.deviceId }?.playbackState
        val channel = play as? SiloCastPlay.Channel
        val pending = SiloCastPendingLaunch(
            contentId = (play as? SiloCastPlay.Title)?.request?.playback?.contentId.orEmpty(),
            targetName = target.pickerTitle,
            title = channel?.channel?.numberedName,
            replacingContentId = previousItem?.playingId,
            replacingSessionId = previousItem?.sessionId,
            channel = channel,
        )
        val disconnectsAtTap = disconnectCount()
        val scopeAtTap = owner ?: viewerNow()
        val waiting = WaitingPlay(target, play, replaceConsent, scopeAtTap)
        waitingPlay.getAndSet(waiting)?.channel?.takeIf { it !== play }?.endFor(channel)
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val self = currentCoroutineContext()[Job] ?: return@launch
            val detail = async {
                if (channel != null) return@async null
                val viewer = scopeAtTap.await()
                val item = launchDetail(pending.contentId)
                if (viewer?.isSameIdentityAs(tokenManager.snapshotCurrentScope()) != true) return@async null
                val title = item?.let(::castDisplayTitle)
                _state.update {
                    if (it.launch?.id == pending.id) it.copy(launch = it.launch.copy(title = title)) else it
                }
                item
            }
            try {
                launchMutex.withLock {
                    val viewer = scopeAtTap.await()
                    ensureConnected(
                        target, allowCrossServer = true, disconnectsAtStart = disconnectsAtTap, launchId = pending.id, isPick = isPick,
                        stillWanted = { waitingPlay.get() === waiting },
                    )
                    markEngaged()
                    val isPicked = prepareRemoteIdentity(play, pending.id, replaceConsent, viewer)
                    if (channel != null) {
                        // Nothing here stops for somebody who did not ask for it. And the TV may have taken it
                        // back as soon as it was ready.
                        requireSameViewer(viewer)
                        if (channel.isOver || _state.value.launch?.id != pending.id) return@launch
                        freeStreamHere.forEach { it(channel) }
                    }
                    val launch = when (play) {
                        is SiloCastPlay.Title -> SiloCastMessage.Launch(launchFor(target, play.request, detail))
                        is SiloCastPlay.Channel -> SiloCastMessage.LaunchChannel(
                            SiloCastChannelLaunchRequest(play.serverId, play.channel.id, play.requestId),
                        )
                    }
                    val isSent = send(launch) {
                        // It may have waited behind another frame for a while.
                        requireSameViewer(viewer)
                        answersCancelledLaunch = false
                        // Mark the launch before the write. A fast TV can answer before
                        // the sending coroutine resumes, especially on a same-title reload.
                        _state.update {
                            if (it.launch?.id == pending.id) {
                                it.copy(launch = it.launch.copy(
                                    isSent = true,
                                    replacingContentId = it.playbackState?.playingId,
                                    replacingSessionId = it.playbackState?.sessionId,
                                    replacingError = it.playbackState?.error,
                                ))
                            } else it
                        }
                        currentCoroutineContext().ensureActive()
                        val stillWanted = channel?.isOver != true && _state.value.launch?.id == pending.id
                        if (stillWanted) {
                            channel?.earlierMayPlay = false
                            waitingPlay.compareAndSet(waiting, null)
                        }
                        stillWanted
                    }
                    if (!isSent) return@launch
                    // A cross-server handoff changes the TV's advertised
                    // server after the socket was opened. Persist the actual
                    // remote session scope, not the target's stale discovery
                    // value, so foreground auto-resume can reattach.
                    rememberTarget(
                        disconnectsAtTap,
                        SiloCastPersistedTarget(
                            deviceId = target.deviceId,
                            name = target.name,
                            serverId = play.serverId,
                            isRoku = target.isRoku,
                            followed = !isPicked,
                        ),
                    )
                }
                awaitLaunch(pending.id)
            } catch (error: CancellationException) {
                // Transport teardown cancels the handoff deferreds. Clear the
                // spinner when this is still the active launch, but do not let a
                // superseded launch overwrite the replacement's state.
                if (isCurrentLaunch(self)) {
                    _state.update {
                        it.launchLost(SiloCastText.Res(CommonR.string.cast_remote_error_lostTv))
                        it.copy(isConnecting = false, connectingDeviceId = null, chosenDeviceId = null, launch = null)
                    }
                }
                throw error
            } catch (error: SiloCastHandoffRefusal) {
                if (!isCurrentLaunch(self)) return@launch
                if (error.reason == SiloCastHandoffCancelReason.ReplaceConfirmationRequired) {
                    // Nothing changed on the TV; the session stays up while the
                    // user decides.
                    _state.update {
                        it.copy(
                            isConnecting = false,
                            connectingDeviceId = null,
                            chosenDeviceId = null,
                            launch = null,
                            pendingReplace = SiloCastReplacePrompt.fromTv(target, play, error.nowPlaying, error.text).copy(owner = scopeAtTap),
                        )
                    }
                } else {
                    // The TV turned this handoff down (another device's play
                    // superseded it, a watch party is on); the session stays.
                    _state.update { it.playFailedOn(target, error.text) }
                    signalFailure(error.text)
                }
            } catch (error: SiloCastUnpickedTv) {
                connectionMutex.withLock {
                    // The viewer may have chosen something else by now, even this TV. Only this launch is over then.
                    if (generation != intentGeneration.get()) {
                        channel?.end(SiloCastChannelOutcome.Dropped)
                        _state.update { if (it.launch?.id == pending.id) it.copy(launch = null) else it }
                        return@launch
                    }
                    // Let go of it, so that the remote asks them to choose a TV.
                    synchronized(lastTargetLock) { lastTargetStore.clear() }
                    suppressReconnect = true
                    runCatching { send(SiloCastMessage.Close()) }
                    channel?.refuse(error.text)
                    closeConnectionLocked()
                    _state.update { it.copy(error = error.text) }
                }
                _launchFeedback.tryEmit(SiloCastLaunchFeedback.Failed)
            } catch (error: Throwable) {
                if (isCurrentLaunch(self)) {
                    _state.update { it.playFailedOn(target, error.castText(CommonR.string.cast_remote_error_unableToCast)) }
                    _launchFeedback.tryEmit(SiloCastLaunchFeedback.Failed)
                }
            } finally {
                detail.cancel()
                if (!waiting.goesAlong) waitingPlay.compareAndSet(waiting, null)
                synchronized(launchJobLock) {
                    if (launchJob === self) launchJob = null
                }
            }
        }
        val previous = synchronized(launchJobLock) {
            val old = launchJob
            launchJob = job
            old
        }
        // From the tap, after the swap: a superseded job can no longer
        // overwrite this launch.
        _state.update {
            it.replaceChannel(play)
            it.copy(launch = pending, pendingReplace = null, error = null, chosenDeviceId = target.deviceId.takeIf { isPick })
        }
        _launchFeedback.tryEmit(SiloCastLaunchFeedback.Sent)
        previous?.cancel(CancellationException("Superseded by a newer remote launch."))
        job.start()
    }

    /** [next] takes the place of the channel on its way, or asked about. */
    private fun SiloCastControllerState.replaceChannel(next: SiloCastPlay?) {
        val nextChannel = next as? SiloCastPlay.Channel
        if (launch?.channel?.let { it !== next && (launch.isSent || it.earlierMayPlay) } == true) nextChannel?.earlierMayPlay = true
        for (channel in listOf(launch?.channel, pendingReplace?.play as? SiloCastPlay.Channel)) {
            if (channel !== next) channel?.endFor(nextChannel)
        }
    }

    /** The viewer went on to [next], or to something that is not a channel. */
    private fun SiloCastPlay.Channel.endFor(next: SiloCastPlay.Channel?) =
        end(next?.let(SiloCastChannelOutcome::Replaced) ?: SiloCastChannelOutcome.Dropped)

    /** [not] is connected, or can't be. Another TV the viewer chose since is still on its way. */
    private fun SiloCastControllerState.chooses(not: SiloCastTarget) =
        if (chosenDeviceId == not.deviceId) copy(chosenDeviceId = null) else this

    /** The TV is gone. Only a TV that had been asked can be playing the channel. */
    private fun SiloCastControllerState.launchLost(why: SiloCastText) {
        val channel = launch?.channel ?: return
        if (launch.isSent) channel.end(SiloCastChannelOutcome.Lost(why)) else if (!channel.goesAlong()) channel.refuse(why)
    }

    private fun SiloCastPlay.Channel.goesAlong() = waitingPlay.get()?.let { it.play === this && it.goesAlong } == true

    /** What the viewer presses now for the TV they chose. Null without a TV. */
    fun press(): SiloCastPress? = _state.value.chosenTv?.let { SiloCastPress(it, viewerNow(), picks.get()) }

    /** [channel] for a TV, as picked by who uses this phone now. */
    fun pick(channel: TvChannel, owner: Deferred<AuthScopeSnapshot?> = viewerNow()): SiloCastPlay.Channel? =
        serverRegistry.activeEntry.value?.let { SiloCastPlay.Channel(it.viewer, channel, owner) }

    /** Whether [press] still counts. */
    suspend fun stands(press: SiloCastPress): Boolean =
        isStillHere(press.owner) && press.intent == picks.get() && press.tv == _state.value.chosenTv

    /** Whether who picked [play] still uses this phone. */
    suspend fun isOfTheViewerHere(play: SiloCastPlay.Channel): Boolean = isStillHere(play.owner)

    private suspend fun isStillHere(owner: Deferred<AuthScopeSnapshot?>): Boolean =
        owner.await()?.isSameIdentityAs(tokenManager.snapshotCurrentScope()) == true

    /** Who uses this phone now, to hand along with what they pick when that takes a while. */
    fun viewerNow(): Deferred<AuthScopeSnapshot?> = scope.async { tokenManager.snapshotCurrentScope() }

    /** A pick belongs to the server, account and profile it was made under. */
    private suspend fun requireSameViewer(viewer: AuthScopeSnapshot?) {
        if (viewer?.isSameIdentityAs(tokenManager.snapshotCurrentScope()) != true) {
            throw SiloCastFailure(CommonR.string.cast_remote_error_serverChanged)
        }
    }

    /** Metadata can change mid-launch, so the timeout follows its id. */
    private suspend fun awaitLaunch(id: String) {
        // The TV answers for a channel whatever comes of it, which a slow source can take most of a minute for.
        val limit = if (_state.value.launch?.channel != null) CHANNEL_START_TIMEOUT_MS else LAUNCH_START_TIMEOUT_MS
        val ended = withTimeoutOrNull(limit) { _state.first { it.launch?.id != id } }
        if (ended == null) failLaunch(SiloCastText.Res(CommonR.string.cast_remote_error_didNotStart), id)
    }

    /** Also holds the [error] for a while: the TV's next report is at most a moment away, and would clear it. */
    private fun SiloCastControllerState.playFailed(error: SiloCastText?): SiloCastControllerState {
        errorStaysUntilMs = nowMs() + ERROR_SHOWN_MS
        launch?.channel?.takeIf { !it.goesAlong() }?.refuse(error)
        return copy(launch = null, error = error)
    }

    /** The viewer may be on another TV by now. The error is not held over that one. */
    private fun SiloCastControllerState.playFailedOn(target: SiloCastTarget, error: SiloCastText): SiloCastControllerState {
        // Once it is sent the TV answers for it. An error here is a connection that broke.
        launchLost(error)
        val ended = if (connectedTarget?.deviceId == target.deviceId) playFailed(error) else copy(launch = null, error = error)
        return ended.copy(isConnecting = false, connectingDeviceId = null).chooses(not = target)
    }

    /** A Roku or an Apple TV reports once when its title ends, then goes quiet, so no later report takes [held] away. */
    private fun clearWhenItsTimeIsUp(held: SiloCastText) {
        val until = errorStaysUntilMs
        heldErrorJob?.cancel()
        heldErrorJob = scope.launch {
            delay(until - nowMs())
            _state.update { if (it.error == held && errorStaysUntilMs == until) it.copy(error = null) else it }
        }
    }

    /** For a Play that ended while the Remote is connected. */
    private fun sayItDidNotStart() {
        _state.update {
            if (it.launch == null) it.playFailed(SiloCastText.Res(CommonR.string.cast_remote_error_didNotStart)) else it
        }
        _launchFeedback.tryEmit(SiloCastLaunchFeedback.Failed)
    }

    private fun failLaunch(message: SiloCastText?, id: String? = null) {
        var failed = false
        _state.update {
            failed = it.launch != null && (id == null || id == it.launch.id)
            if (!failed) return@update it
            it.playFailed(message ?: it.error)
        }
        if (failed) signalFailure(message)
    }

    private fun signalFailure(error: SiloCastText?) {
        if (error?.isFailure != false) _launchFeedback.tryEmit(SiloCastLaunchFeedback.Failed)
    }

    /** The launched item's detail: its display title, and a Roku launch's subtitle ordinal. */
    private suspend fun launchDetail(contentId: String): ItemDetail? =
        try {
            // A warm-up, so the remote's artwork lookup for the same item
            // joins this request instead of fetching it again.
            catalogRepository.getCachedItemDetail(contentId)
                ?: (catalogRepository.warmItemDetail(contentId) as? ApiResult.Success)?.data
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }

    /** The launch as [target] reads it: a Roku takes the combined subtitle ordinal ([SiloCastRokuTracks]). */
    private suspend fun launchFor(
        target: SiloCastTarget,
        request: SiloCastLaunchRequest,
        detail: Deferred<ItemDetail?>,
    ): SiloCastLaunchRequest {
        if (!target.isRoku) return request
        return request.copy(playback = withServerSubtitle(request.playback) { detail.await() })
    }

    private suspend fun withServerSubtitle(playback: SiloCastPlaybackRequest, detail: suspend () -> ItemDetail?): SiloCastPlaybackRequest {
        val subtitle = playback.subtitleTrackIndex
        if (subtitle == null || subtitle < 0) return playback
        val versions = withTimeoutOrNull(ROKU_TRACKS_DETAIL_WAIT_MS) { detail() }?.versions.orEmpty()
        return SiloCastRokuTracks.forRoku(playback, versions)
    }

    private var phoneLaunch: Job? = null

    /** Asks [phone] to play the title. It reads the subtitle like a Roku. */
    fun launchOnPhone(devices: RemoteDevices, phone: RemoteDevice, playback: SiloCastPlaybackRequest) {
        phoneLaunch?.cancel()
        phoneLaunch = scope.launch {
            val viewer = tokenManager.snapshotCurrentScope() ?: return@launch
            val title = withServerSubtitle(playback) { launchDetail(playback.contentId) }
            if (!viewer.isSameIdentityAs(tokenManager.snapshotCurrentScope())) return@launch
            // RemoteDevices belongs to the main thread. A newer pick cancels this one until it gets there.
            withContext(Dispatchers.Main.immediate) { devices.launch(phone, title) }
        }
    }

    private fun isCurrentLaunch(job: Job): Boolean = synchronized(launchJobLock) { launchJob === job }

    private fun disconnectCount(): Int = synchronized(lastTargetLock) { disconnects }

    /** Forgets the saved TV and turns away any save a connection attempt still has pending. */
    private fun forgetLastTarget() {
        synchronized(lastTargetLock) {
            disconnects += 1
            lastTargetStore.clear()
        }
    }

    /**
     * Saves [target] for foreground auto-resume, unless the user disconnected
     * since the connection attempt read [disconnectsAtStart]: a disconnect
     * forgets the TV on purpose, and an attempt it overtook must not bring
     * it back.
     */
    private fun rememberTarget(disconnectsAtStart: Int, target: SiloCastPersistedTarget) {
        synchronized(lastTargetLock) {
            if (disconnects == disconnectsAtStart) lastTargetStore.save(target)
        }
    }

    /**
     * Makes an active Remote Control session the destination for an ordinary
     * Play action. Callers that prepared playback asynchronously can require
     * the original TV and reopen the picker if it changed or disconnected.
     */
    fun launchOnConnectedTarget(
        playback: SiloCastPlaybackRequest,
        expectedDeviceId: String? = null,
    ): Boolean {
        val current = _state.value
        val target = current.destination ?: return false
        if (expectedDeviceId != null && target.deviceId != expectedDeviceId) return false
        val server = serverRegistry.activeEntry.value
        if (server == null) {
            _state.update { it.copy(error = SiloCastText.Res(CommonR.string.cast_remote_error_chooseServer)) }
            return true
        }
        val play = SiloCastPlay.Title(SiloCastLaunchRequest(serverId = server.id, playback = playback))
        val playing = current.playbackState
        val playingContentId = playing?.playingId
        if (playing != null && playingContentId != null &&
            SiloCastReplacePrompt.replacesPlayingTitle(playingContentId, playback.contentId)
        ) {
            // The TV is mid-title and this is a different one: ask first. The
            // same title (a Resume of what is on) goes straight through.
            picks.incrementAndGet()
            _state.update {
                it.replaceChannel(play)
                it.copy(
                    pendingReplace = SiloCastReplacePrompt.beforeSending(target, play, playingContentId, playing.title)
                        .copy(owner = viewerNow()),
                    error = null,
                )
            }
            return true
        }
        launch(target, play)
        return true
    }

    /**
     * Whether a channel picked here is the connected TV's to play, once that TV has said what it can do. Null when it
     * was lost meanwhile or never said so, which the state's error tells: the viewer meant the TV, so nothing starts
     * here instead.
     */
    suspend fun takesChannels(press: SiloCastPress): Boolean? {
        val tv = press.tv
        // It may still be connecting.
        withTimeoutOrNull(CHOSEN_TIMEOUT_MS) { _state.first { it.chosenDeviceId != tv } }
        fun gone(now: SiloCastControllerState) = now.destination?.deviceId != tv
        // For the whole wait, also when the TV keeps coming back and going.
        withTimeoutOrNull(VERSION_TIMEOUT_MS) { _state.first { gone(it) || it.playsChannels != null } }
        val now = _state.value
        if (gone(now)) return null
        if (now.playsChannels == null) {
            _state.update { if (it.launch == null) it.playFailed(SiloCastText.Res(CommonR.string.cast_remote_error_noResponse)) else it }
        }
        return now.playsChannels
    }

    /**
     * As [launchOnConnectedTarget], for a channel. Null when there is no TV, or one that can't play channels from
     * here. One channel takes the place of another without a question. [press] is who picked it and for which TV, if
     * that was earlier.
     */
    fun launchChannelOnConnectedTarget(channel: TvChannel, press: SiloCastPress? = null): SiloCastPlay.Channel? {
        val current = _state.value
        val target = current.destination?.takeIf { current.playsChannels != false && (press == null || press.tv == it.deviceId) } ?: return null
        val owner = press?.owner ?: viewerNow()
        val play = pick(channel, owner) ?: return null
        val playing = current.playbackState
        val title = playing?.contentId?.takeIf { playing.channel == null && it.isNotEmpty() }
        if (title != null) {
            picks.incrementAndGet()
            _state.update {
                it.replaceChannel(play)
                it.copy(
                    pendingReplace = SiloCastReplacePrompt.beforeSending(target, play, title, playing.title).copy(owner = owner),
                    error = null,
                )
            }
        } else {
            launch(target, play, owner = owner)
        }
        return play
    }

    /** Puts [channel] on every screen that plays with the connected TV. False when that one plays alone. */
    fun tuneRooms(devices: RemoteDevices, channel: TvChannel): Boolean =
        _state.value.playbackState.let { devices.tuneRooms(it?.sessionId, it?.channel?.id, channel) }

    /** The user agreed to replace what the TV is playing. */
    fun confirmReplace() {
        var pending: SiloCastPendingReplace? = null
        _state.update {
            pending = it.pendingReplace
            it.copy(pendingReplace = null)
        }
        val choice = pending ?: return
        launch(choice.target, choice.play, choice.consent, owner = choice.owner)
    }

    fun cancelReplace() {
        _state.update {
            (it.pendingReplace?.play as? SiloCastPlay.Channel)?.end(SiloCastChannelOutcome.Dropped)
            it.copy(pendingReplace = null)
        }
    }

    /**
     * The viewer picked [target]. If that takes a new connection, a Play that still waits for this TV goes
     * along. At another address it does not: what the viewer agreed to replace was on at the old one.
     */
    fun connect(target: SiloCastTarget) {
        val generation = intentGeneration.incrementAndGet()
        picks.incrementAndGet()
        cancelAutoResumeProbe()
        val disconnectsAtTap = disconnectCount()
        val pick = target.copy(isPicked = true)
        _state.update { it.copy(chosenDeviceId = pick.deviceId) }
        val play = waitingPlay.get()?.takeIf {
            _state.value.launch?.isSent == false && it.channel?.isOver != true && it.target.deviceId == target.deviceId
        }
        val goesAlong = play != null && pick.isAt(play.target)
        // Still queued, it would lead the Remote back.
        if (goesAlong) play?.goesAlong = true
        else waitingPlay.getAndSet(null)?.channel?.refuse(SiloCastText.Res(CommonR.string.cast_remote_error_didNotStart))
        scope.launch {
            runCatching {
                ensureConnected(pick, disconnectsAtStart = disconnectsAtTap, isPick = true)
                // Whatever came since decides about the Play.
                if (play == null || generation != intentGeneration.get()) return@runCatching
                play.goesAlong = false
                if (_state.value.launch != null) return@runCatching
                if (!goesAlong) sayItDidNotStart()
                else if (waitingPlay.get() === play) launch(pick, play.play, play.consent, owner = play.owner)
            }
                .onFailure { error ->
                    val why = if (error is CancellationException) SiloCastText.Res(CommonR.string.cast_remote_error_lostTv)
                        else error.castText(CommonR.string.cast_remote_error_unableToConnect)
                    // It went along with this connection, which the TV can also have ended.
                    if (goesAlong && generation == intentGeneration.get() && waitingPlay.compareAndSet(play, null)) play?.channel?.refuse(why)
                    if (error !is CancellationException) {
                        _state.update { it.copy(isConnecting = false, connectingDeviceId = null, error = why).chooses(not = pick) }
                    }
                }
        }
    }

    /**
     * This phone moved what it controls to another TV: control it there. The current connection stays
     * until that TV confirms, over a connection of its own, that it plays the moved session.
     */
    fun follow(move: RemoteMove) {
        val from = _state.value.destination ?: return
        val title = lastPlayed?.takeIf { it.sessionId == move.session } ?: return
        val session = move.destination.sessionId ?: return
        val generation = intentGeneration.get()
        val disconnectsAtMove = disconnectCount()
        fun undisturbed(now: SiloCastControllerState = _state.value) = generation == intentGeneration.get() && now.launch == null &&
            now.destination?.deviceId == from.deviceId
        scope.launch {
            startBrowsing()
            val target = withTimeoutOrNull(FOLLOW_SCAN_MS) {
                _state.mapNotNull {
                    it.targets.singleNamed(move.destination.name, roku = move.destination.platform == "roku")
                }.first()
            } ?: return@launch
            // Even a hello says which server and TV this phone belongs to.
            if (serverRegistry.activeEntry.value?.let { target.isOn(it) } != true) return@launch
            if (target.deviceId == from.deviceId || !undisturbed() || !plays(target, session) || !undisturbed()) return@launch
            // The remote keeps showing the title while the connection changes underneath it.
            val pending = SiloCastPendingLaunch(
                contentId = title.contentId.orEmpty(),
                isSent = true,
                targetName = target.pickerTitle,
                title = title.title,
            )
            // A Play from here can start at any moment, and keeps its own launch.
            val taken = _state.updateAndGet { if (undisturbed(it)) it.copy(launch = pending, error = null) else it }
            if (taken.launch?.id != pending.id) return@launch
            try {
                ensureConnected(
                    target.copy(isPicked = false), disconnectsAtStart = disconnectsAtMove, launchId = pending.id, goodbye = true,
                    stillWanted = { generation == intentGeneration.get() },
                )
                markEngaged()
                awaitLaunch(pending.id)
            } catch (error: CancellationException) {
                _state.update { if (it.launch?.id == pending.id) it.copy(launch = null) else it }
                throw error
            } catch (error: Exception) {
                failLaunch(error.castText(CommonR.string.cast_remote_error_unableToConnect), pending.id)
                _state.update { if (it.launch == null) it.copy(isConnecting = false, connectingDeviceId = null) else it }
            }
        }
    }

    /** Asks [target] what it plays without touching the current connection. */
    private suspend fun plays(target: SiloCastTarget, sessionId: String): Boolean {
        val connection = try {
            val key = if (target.transport == SiloCastTransport.Sealed) sealedPairingKey(target) else null
            withContext(Dispatchers.IO) { dial(target, key) }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.i(TAG, "Could not ask the destination TV what it plays: ${error.message}")
            return false
        }
        fun write(message: SiloCastMessage) =
            connection.writeFrame(json.encodeToString(SiloCastMessage.serializer(), message).encodeToByteArray())
        // Closing the socket is what ends a blocked read.
        val answer = scope.async {
            runCatching {
                write(SiloCastMessage.Hello(makeHello(passive = true)))
                while (true) {
                    val frame = connection.readFrame() ?: break
                    when (val message = SiloCastMessage.decodeOrNull(json, frame.decodeToString())) {
                        is SiloCastMessage.State -> if (message.state.sessionId == sessionId) return@runCatching true
                        is SiloCastMessage.Ping -> write(SiloCastMessage.Pong())
                        else -> Unit
                    }
                }
                false
            }.getOrDefault(false)
        }
        return try {
            withTimeoutOrNull(FOLLOW_CONFIRM_MS) { answer.await() } == true
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                runCatching { write(SiloCastMessage.Close()) }
                runCatching { connection.close() }
            }
        }
    }

    /**
     * User-initiated disconnect: also forgets the persisted target so a later
     * foreground probe doesn't silently reattach to a TV the user let go of.
     */
    fun disconnect() {
        intentGeneration.incrementAndGet()
        picks.incrementAndGet()
        // A Play still connecting goes with the session: left running, it
        // would dial the TV the user just let go of and report its failure.
        // No longer current, its error handling leaves the state alone.
        val pendingLaunch = synchronized(launchJobLock) { launchJob.also { launchJob = null } }
        pendingLaunch?.cancel(CancellationException("Remote Control was turned off."))
        forgetLastTarget()
        cancelReconnect()
        cancelAutoResumeProbe()
        suppressReconnect = true
        // The close below can wait behind a connection attempt for seconds.
        // The UI lets go now, so nothing reads as connected, and no Play is
        // sent to this TV, in between.
        val closing = session
        _state.value.replaceChannel(null)
        waitingPlay.getAndSet(null)?.channel?.end(SiloCastChannelOutcome.Dropped)
        clearSessionState()
        // No report from the TV will take it away any more.
        _state.update { it.copy(error = null, chosenDeviceId = null) }
        if (closing == null) return
        scope.launch {
            connectionMutex.withLock {
                // If a newer Play failed before taking this lock, this exact
                // transport is still ours to close.
                if (session !== closing) return@withLock
                runCatching { send(SiloCastMessage.Close()) }
                if (session === closing) {
                    // The visible state was cleared synchronously. A Play that
                    // arrived during the Close write owns the UI now.
                    teardownTransportLocked()
                    sessionIsAutoResumed = false
                }
            }
        }
    }

    /**
     * Sends the explicit command for what the remote shows, never
     * `play_pause`: two people toggling at once would cancel each other out.
     */
    fun playPause() {
        setPlaying(!isPlaying())
    }

    /** Idempotent transport command, used by the remote, the mini-bar and Android system media controls. */
    fun setPlaying(playing: Boolean) {
        synchronized(volumeStateLock) {
            if (!_state.value.isConnected) return
            if (!playing && _state.value.playbackState?.channel?.canPause == false) return
            clock.setOptimisticPlaying(playing, nowMs())
            _state.update { it.copy(isPlaying = playing) }
            sendControl(if (playing) SiloCastControlCommand.play() else SiloCastControlCommand.pause())
        }
    }

    fun seek(seconds: Double) {
        synchronized(volumeStateLock) {
            if (!_state.value.isConnected) return
            // A channel keeps only so much, and where it is now is unknown while the TV does not say.
            val channel = _state.value.playbackState?.channel
            val to = if (channel == null) seconds else seconds.coerceIn(channel.span ?: return)
            clock.setOptimisticTime(to, nowMs())
            sendControl(SiloCastControlCommand.seek(to))
        }
    }

    fun selectAudioTrack(trackId: Long) {
        sendControl(SiloCastControlCommand.selectAudioTrack(trackId))
    }

    fun selectSubtitleTrack(trackId: Long?) {
        sendControl(SiloCastControlCommand.selectSubtitleTrack(trackId))
    }

    fun selectQuality(qualityId: String) {
        sendControl(SiloCastControlCommand.setQuality(qualityId))
    }

    fun setPlaybackSpeed(speed: Double) {
        if (_state.value.supportsPlaybackSpeed) sendControl(SiloCastControlCommand.setPlaybackSpeed(speed))
    }

    fun performAction(action: SiloCastContextAction) {
        if (SiloCastFeature.ContextActions !in tvFeatures ||
            _state.value.playbackState?.contextActions?.none { it.id == action.id } != false
        ) return
        synchronized(volumeStateLock) {
            if (!feedback.beginAction(action.id, nowMs())) return
        }
        val command = SiloCastControlCommand(name = SiloCastControlCommand.ContextAction, value = action.id)
        if (action.name == SiloCastContextAction.PlayNext) playNext(command) else sendControl(command)
    }

    fun playNext() = playNext(SiloCastControlCommand.playNext())

    private fun playNext(command: SiloCastControlCommand) {
        val current = _state.value
        val item = current.playbackState ?: return
        if (!current.isConnected || current.launch != null || !item.hasNextEpisode) return
        val pending = SiloCastPendingLaunch(
            contentId = "",
            isSent = true,
            replacingContentId = item.contentId,
            targetName = current.connectedTarget?.pickerTitle,
            title = item.nextEpisodeTitle,
            isNextEpisode = true,
            replacingSessionId = item.sessionId,
            replacingError = item.error,
        )
        _state.update {
            if (it.launch == null && it.connectedTarget == current.connectedTarget && it.playbackState?.contentId == item.contentId) {
                it.copy(launch = pending, error = null)
            } else it
        }
        if (_state.value.launch?.id != pending.id) return
        _launchFeedback.tryEmit(SiloCastLaunchFeedback.Sent)
        sendControl(command, pending.id)
        scope.launch { awaitLaunch(pending.id) }
    }

    /** Back to live and playing, from a pause too. */
    fun goLive() {
        if (!_state.value.isConnected || _state.value.playbackState?.channel == null) return
        synchronized(volumeStateLock) {
            clock.setOptimisticPlaying(true, nowMs())
            _state.update { it.copy(isPlaying = true) }
            sendControl(SiloCastControlCommand.goLive())
        }
    }

    /** Also ends a channel that is still on its way: the TV may have nothing else to name yet. */
    fun stopPlayback() {
        picks.incrementAndGet()
        val opening = _state.value.launch?.takeIf { it.channel != null }
        if (opening != null) {
            val job = synchronized(launchJobLock) { launchJob.also { launchJob = null } }
            job?.cancel(CancellationException("Stopped on the remote."))
            opening.channel?.end(SiloCastChannelOutcome.Dropped)
            _state.update { if (it.launch?.id == opening.id) it.copy(launch = null, error = null) else it }
        }
        // Also one that is between two connections.
        waitingPlay.get()?.takeIf { it.channel != null }?.let {
            it.channel?.end(SiloCastChannelOutcome.Dropped)
            waitingPlay.compareAndSet(it, null)
        }
        sendControl(SiloCastControlCommand.stop(), namesSession = opening == null)
    }

    fun setVolume(volume: Double) {
        val clamped = volume.coerceIn(0.0, 1.0)
        synchronized(volumeStateLock) {
            if (_state.value.playbackState != null) {
                applyOptimisticVolumeLocked(clamped, nowMs())
            }
            sendControl(SiloCastControlCommand.setVolume(clamped))
        }
    }

    fun setMuted(muted: Boolean) {
        synchronized(volumeStateLock) {
            val now = nowMs()
            volumeReconciler.clearVolume()
            pendingReceipts.remove(SiloCastControlCommand.SetVolume)
            volumeReconciler.requestedMuted(muted, now)
            _state.update { state ->
                state.copy(playbackState = state.playbackState?.copy(isMuted = muted))
            }
            sendControl(SiloCastControlCommand.setMuted(muted))
        }
    }

    /**
     * Applies one physical volume-button step while the foreground full remote
     * owns those keys. Muted volume-down is intentionally a consumed no-op;
     * volume-up unmutes and advances from the retained level, not display zero.
     *
     * @return true when the remote owned and consumed the button press.
     */
    fun stepVolumeOptimistic(step: Int): Boolean {
        if (step != -1 && step != 1) return false
        synchronized(volumeStateLock) {
            val playback = _state.value.playbackState ?: return false
            // A TV that can only mute has no level to step; the keys stay the phone's.
            if (_state.value.launch != null || _state.value.volumeMuteOnly ||
                !_state.value.isConnected ||
                !appInForeground ||
                !remoteScreenVisible ||
                playback.isIdle
            ) {
                return false
            }

            if (playback.isMuted && step < 0) return true
            if (playback.isMuted) {
                val now = nowMs()
                volumeReconciler.clearVolume()
                pendingReceipts.remove(SiloCastControlCommand.SetVolume)
                volumeReconciler.requestedMuted(isMuted = false, atMs = now)
                _state.update { state ->
                    state.copy(playbackState = state.playbackState?.copy(isMuted = false))
                }
                sendControl(SiloCastControlCommand.setMuted(false))
            }

            val next = (playback.volume + step.toDouble() / VOLUME_STEPS).coerceIn(0.0, 1.0)
            if (next != playback.volume) {
                applyOptimisticVolumeLocked(next, nowMs())
                sendControl(SiloCastControlCommand.setVolume(next))
            }
            return true
        }
    }

    /** Must be called while holding [volumeStateLock]. */
    private fun applyOptimisticVolumeLocked(volume: Double, atMs: Long) {
        val playback = _state.value.playbackState ?: return
        val isMuted = volume <= SILENT_VOLUME
        pendingReceipts.remove(SiloCastControlCommand.SetMuted)
        volumeReconciler.requested(volume, atMs)
        if (playback.isMuted != isMuted) {
            volumeReconciler.requestedMuted(isMuted, atMs)
        }
        _state.update { state ->
            state.copy(
                playbackState = state.playbackState?.copy(
                    volume = volume,
                    isMuted = isMuted,
                ),
            )
        }
    }

    /** Whether volume-key up/repeat events should stay consumed by the remote. */
    fun shouldInterceptHardwareVolumeKeys(): Boolean =
        _state.value.launch == null && !_state.value.volumeMuteOnly &&
            _state.value.isConnected &&
            appInForeground &&
            remoteScreenVisible &&
            _state.value.playbackState?.isIdle == false

    fun setVideoGravity(value: String) {
        sendControl(SiloCastControlCommand.setVideoGravity(value))
    }

    fun setSubtitleSyncMs(milliseconds: Int) {
        synchronized(volumeStateLock) {
            val current = _state.value
            if (!current.isConnected || current.launch != null || current.playbackState?.supportsSubtitleDelay != true) return
            feedback.requestDelay(milliseconds, nowMs())
            _state.update { it.copy(playbackState = it.playbackState?.copy(subtitleSyncMs = milliseconds)) }
            sendControl(SiloCastControlCommand.setSubtitleSyncMs(milliseconds))
        }
    }

    fun setSubtitlePosition(value: String) {
        sendControl(SiloCastControlCommand.setSubtitlePosition(value))
    }

    fun displayTime(): Double = clock.displayTime(nowMs())

    fun isPlaying(): Boolean = clock.isPlaying(nowMs())

    /** The full remote is on screen — counts as user engagement, so an
     *  auto-resumed session won't let go quietly while it's visible. */
    fun setRemoteScreenVisible(visible: Boolean) {
        remoteScreenVisible = visible
        if (visible) markEngaged()
    }

    fun onAppForeground() {
        appInForeground = true
        if (session != null) {
            // Validate liveness immediately rather than waiting out the
            // heartbeat interval on a socket that died while backgrounded.
            scope.launch { runCatching { send(SiloCastMessage.Ping()) } }
            return
        }
        if (reconnectJob != null || _state.value.isReconnecting) return
        attemptAutoResumeIfIdle()
    }

    fun onAppBackground() {
        appInForeground = false
        // A half-finished probe can't complete while suspended; an unengaged
        // auto-resumed session shouldn't outlive the app being visible.
        cancelAutoResumeProbe()
        if (sessionIsAutoResumed) {
            quietDisconnect()
        }
    }

    /**
     * Silently reattaches to the last-controlled TV when the app comes to the
     * foreground with no session, *if* that TV is currently playing per its
     * Bonjour `playing` TXT flag. Idle TVs are never touched — a bare
     * connection would flip them into the standby takeover screen.
     */
    fun attemptAutoResumeIfIdle() {
        if (session != null || reconnectJob != null || autoResumeJob != null) return
        val persisted = lastTargetStore.load() ?: return
        if (!AndroidServerRegistry.serverIdsMatch(
                persisted.serverId,
                serverRegistry.activeEntry.value?.id,
            )
        ) {
            return
        }

        val probe = scope.launch(start = CoroutineStart.LAZY) {
            try {
                startBrowsing()
                // Not the browser's own list: only this one keeps a paired Roku sealed, whatever the network says.
                val match = withTimeoutOrNull(AUTO_RESUME_SCAN_MS) {
                    _state.mapNotNull { state ->
                        state.targets.firstOrNull { it.deviceId == persisted.deviceId && it.isPlaying && it.isRoku == persisted.isRoku }
                    }.first()
                } ?: return@launch
                if (session != null || !appInForeground) return@launch
                try {
                    ensureConnected(match.copy(isPicked = !persisted.followed), passive = true)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    return@launch
                }
            } finally {
                if (autoResumeJob === currentCoroutineContext()[Job]) autoResumeJob = null
            }
        }
        autoResumeJob = probe
        probe.start()
    }

    private fun cancelAutoResumeProbe() {
        autoResumeJob?.cancel()
        autoResumeJob = null
    }

    private fun sendControl(command: SiloCastControlCommand, launchId: String? = null, namesSession: Boolean = true) {
        // Any outbound command counts as user engagement — the session is no
        // longer a passive auto-resume attachment after this.
        markEngaged()
        val transport = controlTransport
        val tagged = if (transport != null && SiloCastFeature.CommandReceipt in tvFeatures) {
            val id = UUID.randomUUID().toString()
            synchronized(volumeStateLock) {
                val key = when (command.name) {
                    SiloCastControlCommand.Play, SiloCastControlCommand.Pause -> SiloCastControlCommand.Play
                    else -> command.name
                }
                pendingReceipts[key] = PendingReceipt(id, launchId, command.value)
            }
            command.copy(commandId = id, sessionId = _state.value.playbackState?.sessionId?.takeIf { namesSession })
        } else command
        if (transport == null ||
            controlCommands.trySend(QueuedControlCommand(tagged, transport, launchId)).isFailure
        ) {
            val error = SiloCastText.Res(CommonR.string.cast_remote_error_unavailable)
            if (launchId != null) failLaunch(error, launchId) else _state.update { it.copy(error = error) }
        }
    }

    /**
     * The user engaged with this session: it is no longer a silent auto-resume
     * attachment, and a TV that tracks presence hears so.
     */
    private fun markEngaged() {
        sessionIsAutoResumed = false
        sendPresenceIfEngaged()
    }

    /** Tells a TV that lists `presence` this passive connection is now active. */
    private fun sendPresenceIfEngaged() {
        if (!sessionPassive || sessionIsAutoResumed || SiloCastFeature.Presence !in tvFeatures) return
        // The engagement belongs to this connection; a reconnect before the
        // write must not hand it to the replacement.
        val connection = session ?: return
        sessionPassive = false
        scope.launch {
            runCatching {
                val payload = json.encodeToString(
                    SiloCastMessage.serializer(),
                    SiloCastMessage.Presence(SiloCastPresence(passive = false)),
                ).encodeToByteArray()
                sendMutex.withLock {
                    if (session !== connection) return@withLock
                    withContext(Dispatchers.IO) { connection.writeFrame(payload) }
                }
            }
        }
    }

    private suspend fun ensureConnected(
        target: SiloCastTarget,
        allowCrossServer: Boolean = false,
        passive: Boolean = false,
        // Read when the request is made, not once it holds the lock: a
        // disconnect can come while it waits behind another attempt.
        disconnectsAtStart: Int = disconnectCount(),
        launchId: String? = null,
        /** Tell the TV this phone is leaving, so it does not wait for it to come back. */
        goodbye: Boolean = false,
        /** The viewer chose [target] just now. Everything else is content with the connection there is. */
        isPick: Boolean = false,
        /** Read under the lock: a Play that got there first keeps its TV. */
        stillWanted: () -> Boolean = { true },
    ) = connectionMutex.withLock {
        // An uncontended lock does not notice a cancelled caller, which must
        // not mark a connection as starting.
        currentCoroutineContext().ensureActive()
        if (!stillWanted()) throw CancellationException("Superseded by a newer request.")
        val activeServer = serverRegistry.activeEntry.value
            ?: throw SiloCastFailure(CommonR.string.cast_remote_error_chooseServer)
        val activeServerId = activeServer.id
        val targetsActiveServer = target.isOn(activeServer)
        if (!targetsActiveServer && !(allowCrossServer && target.version >= SiloCastProtocol.version)) {
            throw SiloCastFailure(CommonR.string.cast_remote_error_differentServer)
        }
        if (passive && (session != null || reconnectJob != null || !appInForeground || _state.value.launch != null)) return@withLock
        if (disconnectsAtStart != disconnectCount()) throw CancellationException("Disconnected before connect")
        // Saved under the active server's key: a TV matched by deployment
        // identity advertises another address's key, which auto-resume
        // would no longer recognise as this server.
        fun remember() {
            if (!targetsActiveServer) return
            rememberTarget(
                disconnectsAtStart,
                SiloCastPersistedTarget(
                    deviceId = target.deviceId,
                    name = target.name,
                    serverId = activeServerId,
                    isRoku = target.isRoku,
                    followed = controlTransport?.target?.isPicked != true,
                ),
            )
        }
        // A pick is for what answers at that address now. A connection to another address is not it, nor
        // is one the Remote made by itself.
        val open = _state.value.connectedTarget?.takeIf { session?.isConnected == true && it.isAt(target) }
        if (open != null && (open.isPicked || !isPick)) {
            if (!passive) {
                markEngaged()
                _state.update { it.copy(isAutoResuming = false, chosenDeviceId = null) }
                remember()
            }
            return@withLock
        }
        reconnectJob?.cancel()
        reconnectJob = null
        if (goodbye) {
            runCatching { send(SiloCastMessage.Close()) }
            // The write can take a while. A Play that started meanwhile keeps its launch, and connects anew.
            closeConnectionLocked(launchId, keepPendingLaunch = true)
            if (!stillWanted()) throw CancellationException("Superseded by a newer request.")
        } else {
            // The viewer lets go of a TV that was asked already.
            if (isPick) _state.value.launch?.takeIf { it.isSent && it.id != launchId }?.channel?.end(SiloCastChannelOutcome.Dropped)
            closeConnectionLocked(launchId)
        }
        suppressReconnect = false
        reconnectAttempts = 0
        _state.update {
            it.copy(
                isConnecting = true,
                connectingDeviceId = target.deviceId,
                isReconnecting = false,
                error = null,
            )
        }
        try {
            openSessionLocked(target, passive, disconnectsAtStart)
        } catch (e: IOException) {
            // The TV's app may have started again, and listens on another port since. Only for a pick: nothing
            // that this phone does by itself goes to an address the viewer has not seen in the list.
            val moved = if (isPick) browser.findAgain(target) else null
            if (moved == null || moved.serverId != target.serverId) throw e
            openSessionLocked(moved.copy(isPicked = target.isPicked), passive, disconnectsAtStart)
        }
        remember()
    }

    private fun SiloCastTarget.isOn(server: ServerEntry): Boolean =
        AndroidServerRegistry.serversMatch(serverId, serverIdentity, server.id, server.verifiedServerId)

    private fun SiloCastTarget.isAt(other: SiloCastTarget): Boolean =
        deviceId == other.deviceId && host == other.host && port == other.port && transport == other.transport

    /** Opens the transport and starts the read/heartbeat loops. Caller must
     *  hold [connectionMutex] and have torn the previous transport down.
     *  State only flips to connected after the hello is on the wire, so a
     *  half-open failure never leaves a zombie session behind. */
    private suspend fun openSessionLocked(
        target: SiloCastTarget,
        passive: Boolean,
        disconnectsAtStart: Int = disconnectCount(),
    ) {
        // Captured from inside the withContext block: if this coroutine is
        // cancelled while the blocking connect is in flight, withContext
        // discards the block's result and throws — the catch below is then
        // the only reference that can close the already-opened socket.
        var created: SiloCastConnection? = null
        try {
            val pairingKey = if (target.transport == SiloCastTransport.Sealed) sealedPairingKey(target) else null
            withContext(Dispatchers.IO) {
                created = dial(target, pairingKey)
            }
            val newSession = created ?: throw SiloCastFailure(CommonR.string.cast_remote_error_connectionFailed)
            session = newSession
            negotiatedVersion = CompletableDeferred()
            missedHeartbeats = 0
            tvFeatures = emptySet()
            _state.update { it.copy(playsChannels = null) }
            sessionPassive = passive
            // Before the read loop starts: the TV's hello can arrive at once,
            // and must not read an unset flag as engagement.
            if (passive) sessionIsAutoResumed = true
            send(SiloCastMessage.Hello(makeHello(passive)))
            currentCoroutineContext().ensureActive()
            // A disconnect clears the visible target synchronously. Serialize
            // that decision with publication so an in-flight dial cannot undo it.
            synchronized(lastTargetLock) {
                if (suppressReconnect || disconnectsAtStart != disconnects) {
                    throw CancellationException("Disconnected during connect")
                }
                controlTransport = ControlTransport(newSession, target)
                _state.update {
                    it.copy(
                        connectedTarget = target,
                        isAutoResuming = passive,
                        connectingDeviceId = null,
                        isConnecting = false,
                        isReconnecting = false,
                        error = null,
                    ).chooses(not = target)
                }
            }
            readJob = scope.launch { readLoop(newSession) }
            heartbeatJob = scope.launch { heartbeatLoop(newSession) }
            if (passive) scope.launch {
                // A reconnect to an already confirmed passive session must
                // prove it is still playing, exactly as the initial probe did.
                val confirmed = withTimeoutOrNull(AUTO_RESUME_CONFIRM_TIMEOUT_MS) {
                    _state.first { !it.isAutoResuming || session !== newSession }
                }
                if (confirmed == null && session === newSession && _state.value.isAutoResuming) quietDisconnect()
            }
        } catch (t: Throwable) {
            runCatching { created?.close() }
            if (session == null || session === created) {
                session = null
                if ((passive || disconnectsAtStart != disconnectCount()) && !_state.value.isReconnecting) {
                    // Cancellation can arrive after Play has stored a new launch.
                    // Retire only the probe's progress, never the user's request.
                    sessionIsAutoResumed = false
                    _state.update { it.copy(isConnecting = false, connectingDeviceId = null, isAutoResuming = false) }
                }
            }
            throw t
        }
    }

    /**
     * Dials [target] over the transport its record fixed. A Roku that can't
     * be reached is almost always one whose Silo app isn't open: a phone may
     * not launch it (Roku forbids ECP from phone apps), so say so.
     */
    private fun dial(target: SiloCastTarget, pairingKey: ByteArray?): SiloCastConnection {
        if (!target.isRoku) return SiloCastDialer.dial(target, pairingKey = null, CONNECT_TIMEOUT_MS)
        return try {
            SiloCastDialer.dial(target, pairingKey, CONNECT_TIMEOUT_MS)
        } catch (e: SiloCastPairingRefusedException) {
            throw SiloCastFailure(pairingChangedMessage(target), e)
        } catch (e: IOException) {
            throw SiloCastFailure(openSiloOnRokuMessage(target), e)
        }
    }

    /** The stored key for a sealed Roku, or a message telling the user to scan its pairing code. */
    private fun sealedPairingKey(target: SiloCastTarget): ByteArray {
        pairingProblem(target)?.let { throw SiloCastFailure(it) }
        return checkNotNull(pairingKeyFor(target.deviceId))
    }

    private fun pairingKeyFor(deviceId: String): ByteArray? =
        rememberedRokus.value.firstOrNull { it.deviceId == deviceId }?.pairingKey

    private fun pairingProblem(target: SiloCastTarget): SiloCastText? {
        val key = pairingKeyFor(target.deviceId)
            ?: return SiloCastText.Res(CommonR.string.cast_remote_error_requiresPairing, target.name)
        // TXT `kid` names the Roku's current key; a reset draws a new one.
        if (target.keyId != null && target.keyId != SiloCastSealed.keyId(key)) return pairingChangedMessage(target)
        return null
    }

    private fun pairingChangedMessage(target: SiloCastTarget): SiloCastText =
        SiloCastText.Res(CommonR.string.cast_remote_error_pairingChanged, target.name)

    private fun openSiloOnRokuMessage(target: SiloCastTarget): SiloCastText =
        SiloCastText.Res(CommonR.string.cast_remote_error_openSiloOnRoku, target.name)

    private fun makeHello(passive: Boolean): SiloCastHello {
        val server = serverRegistry.activeEntry.value
        return SiloCastHello(
            role = SiloCastPeerRole.Phone,
            deviceName = deviceNameProvider(),
            deviceId = deviceIdProvider(),
            serverId = server?.id,
            serverName = server?.displayName,
            supportedVersions = SiloCastProtocol.supportedVersions,
            serverIdentity = server?.deploymentIdentity,
            features = SiloCastFeature.phoneFeatures,
            passive = if (passive) true else null,
        )
    }

    /** Returns whether the viewer had picked the TV that is ready now. */
    private suspend fun prepareRemoteIdentity(
        play: SiloCastPlay,
        launchId: String,
        replaceConsent: SiloCastReplaceConsent?,
        viewer: AuthScopeSnapshot?,
    ): Boolean {
        val version = awaitHandoffStep(VERSION_TIMEOUT_MS, CommonR.string.cast_remote_error_noResponse) { negotiatedVersion.await() }
        if (version != SiloCastProtocol.version || play is SiloCastPlay.Channel && SiloCastFeature.LiveTv !in tvFeatures) {
            throw SiloCastFailure(CommonR.string.cast_remote_error_updateBoth)
        }
        requireSameViewer(viewer)

        val server = serverRegistry.activeEntry.value
            ?: throw SiloCastFailure(CommonR.string.cast_remote_error_chooseServer)
        if (server.id != play.serverId) throw SiloCastFailure(CommonR.string.cast_remote_error_serverChanged)
        val profileId = tokenManager.getProfileId()?.takeIf { it.isNotBlank() }
            ?: throw SiloCastFailure(CommonR.string.cast_remote_error_chooseProfile)
        val scope = tokenManager.snapshotCurrentScope()
            ?: throw SiloCastFailure(CommonR.string.cast_remote_error_accountUnavailable)
        if (scope.serverId != server.id) throw SiloCastFailure(CommonR.string.cast_remote_error_serverChanged)

        val handoff = PendingHandoff(requestId = UUID.randomUUID().toString(), serverUrl = server.url)
        pendingHandoff = handoff
        lastOffer = handoff.requestId to launchId
        var challenge: SiloCastHandoffChallenge? = null
        try {
            // What this connection leads to counts, not what was asked for. Closing it ends the handoff.
            val tv = controlTransport ?: throw SiloCastFailure(CommonR.string.cast_remote_error_notConnected)
            // Without a pick the TV hears only what the offer cannot do without.
            val isPicked = tv.target.isPicked
            send(
                SiloCastMessage.HandoffOffer(
                    SiloCastHandoffOffer(
                        requestId = handoff.requestId,
                        serverId = server.id,
                        serverURL = server.url,
                        serverName = if (isPicked) server.displayName else null,
                        profileId = profileId,
                        profileName = if (isPicked) profileNameProvider(profileId) else null,
                        userId = serverRegistry.activeAccount.value
                            ?.takeIf { it.localAccountId == scope.accountId }?.serverUserId,
                        // Metadata warms alongside the connection. Never delay the offer for it.
                        title = if (isPicked) _state.value.launch?.takeIf { it.id == launchId }?.title else null,
                        serverIdentity = server.deploymentIdentity,
                        resumeToken = if (isPicked) resumeTokens.token(tv.target.deviceId, server.id, scope.accountId, profileId) else null,
                        replaceConfirmed = if (replaceConsent != null) true else null,
                        replacingContentId = replaceConsent?.contentId,
                    ),
                ),
                tv.connection,
            )
            // When the TV is reusing an already-active identity for this
            // controller/server/profile (e.g. switching items mid-playback),
            // it skips the challenge and replies handoff_ready directly —
            // waiting only on the challenge would deadlock into a timeout.
            val readyOrChallenge = awaitHandoffStep(CHALLENGE_TIMEOUT_MS, CommonR.string.cast_remote_error_noHandshake) {
                select<Any> {
                    handoff.handoffReady.onAwait { it }
                    handoff.handoffChallenge.onAwait { it }
                }
            }
            val ready: SiloCastHandoffReady = when (readyOrChallenge) {
                is SiloCastHandoffReady -> readyOrChallenge
                is SiloCastHandoffChallenge -> {
                    // Whoever plays the moved film is signed in already, and asks for nothing.
                    if (!isPicked) throw SiloCastUnpickedTv()
                    challenge = readyOrChallenge
                    val lookup = deviceLoginApi
                        .lookupDeviceLoginForScope(scope.withProfile(profileId), readyOrChallenge.userCode)
                        .successOrThrow()
                    if (!(
                            lookup.matchCode == readyOrChallenge.matchCode &&
                                lookup.clientPurpose == "remote_playback" &&
                                lookup.temporary == true
                            )
                    ) {
                        throw SiloCastFailure(CommonR.string.cast_remote_error_codeUnverified)
                    }
                    requireSameViewer(viewer)

                    deviceLoginApi
                        .approveRemotePlaybackForScope(scope.withProfile(profileId), readyOrChallenge.userCode)
                        .successOrThrow()
                    // A wakeup only. The receiver still verifies approval with the server.
                    if (SiloCastFeature.HandoffApproved in tvFeatures) {
                        send(SiloCastMessage.HandoffApproved(SiloCastHandoffApproved(handoff.requestId)))
                    }
                    awaitHandoffStep(READY_TIMEOUT_MS, CommonR.string.cast_remote_error_profileTimeout) {
                        handoff.handoffReady.await()
                    }
                }
                else -> throw SiloCastFailure(CommonR.string.cast_remote_error_unexpectedReply)
            }
            if (!(AndroidServerRegistry.serverIdsMatch(ready.serverId, server.id) && ready.profileId == profileId)) {
                throw SiloCastFailure(CommonR.string.cast_remote_error_differentProfile)
            }
            if (isPicked) resumeTokens.store(ready.resumeToken, tv.target.deviceId, server.id, scope.accountId, profileId)
            return isPicked
        } catch (t: Throwable) {
            // Superseding a launch cancels this coroutine. Finish the old
            // handoff's server/TV cleanup before releasing launchMutex so the
            // replacement cannot overlap the abandoned credential exchange.
            withContext(NonCancellable) {
                runCatching {
                    challenge?.let {
                        deviceLoginApi.denyDeviceLoginForScope(scope.withProfile(profileId), it.userCode)
                    }
                }
                // A refusal came from the TV, which has already let the offer go.
                if (t !is SiloCastHandoffRefusal) {
                    runCatching {
                        send(
                            SiloCastMessage.HandoffCancel(
                                SiloCastHandoffCancel(
                                    requestId = handoff.requestId,
                                    reason = SiloCastHandoffCancelReason.ControllerCancelled,
                                    message = t.message,
                                ),
                            ),
                        )
                    }
                }
            }
            throw t
        } finally {
            if (pendingHandoff === handoff) pendingHandoff = null
        }
    }

    private suspend fun readLoop(activeSession: SiloCastConnection) {
        try {
            while (true) {
                val payload = withContext(Dispatchers.IO) { activeSession.readFrame() } ?: break
                if (session !== activeSession) break
                // A kind added after this build is skipped, not fatal.
                SiloCastMessage.decodeOrNull(json, payload.decodeToString())?.let { handleMessage(activeSession, it) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            // A deliberate teardown (ours or the TV's goodbye) surfaces here
            // as "Socket closed" — expected, so no alarming stack trace.
            if (suppressReconnect || session !== activeSession) {
                Log.i(TAG, "SiloCast read loop ended after deliberate close: ${t.message}")
            } else {
                Log.w(TAG, "SiloCast read loop ended", t)
            }
        } finally {
            // Guard: the old session's read loop can outlive a reconnect and
            // must not clobber the fresh session's state.
            if (session === activeSession) {
                if (suppressReconnect) {
                    connectionMutex.withLock {
                        if (session === activeSession) closeKeepingPendingLaunch()
                    }
                } else {
                    val target = _state.value.connectedTarget
                    val reason = if (target?.isRoku == true) {
                        SiloCastText.Res(CommonR.string.cast_remote_error_lostRoku, target.name)
                    } else {
                        SiloCastText.Res(CommonR.string.cast_remote_error_lostTv)
                    }
                    beginReconnect(activeSession, reason)
                }
            }
        }
    }

    /**
     * Pings every 3 s; only a `pong` resets the miss counter (any other
     * inbound traffic can't mask a broken receive path). Three misses tear
     * the transport down, which routes into the reconnect path.
     */
    private suspend fun heartbeatLoop(activeSession: SiloCastConnection) {
        while (session === activeSession) {
            delay(HEARTBEAT_INTERVAL_MS)
            if (session !== activeSession) return
            missedHeartbeats += 1
            if (missedHeartbeats > MAX_MISSED_HEARTBEATS) {
                Log.w(TAG, "SiloCast heartbeat: TV stopped answering")
                // Closing the socket wakes the read loop, whose finally block
                // owns the reconnect decision.
                runCatching { activeSession.close() }
                return
            }
            runCatching { send(SiloCastMessage.Ping()) }
        }
    }

    /**
     * Transport dropped without a goodbye: keep the target and retry with
     * 1–4 s backoff (up to 5 attempts) while the UI shows "Reconnecting…".
     * After a connection that held, one more attempt comes before them, at
     * once. A connection that did not hold counts as another failed attempt, or
     * a TV that hangs up after each hello would be dialled forever.
     */
    private fun beginReconnect(deadSession: SiloCastConnection, reason: SiloCastText) {
        val target = _state.value.connectedTarget
        if (target == null || suppressReconnect || _state.value.isAutoResuming) {
            scope.launch { connectionMutex.withLock { if (session === deadSession) closeKeepingPendingLaunch() } }
            return
        }
        scope.launch {
            connectionMutex.withLock {
                // Re-check under the mutex: a user-driven ensureConnected can
                // race the dying read loop and already own a fresh session —
                // tearing that down here would kill the connection they just
                // opened.
                if (session !== deadSession || suppressReconnect || reconnectJob != null) return@launch
                val held = controlTransport?.greetedAtMs?.let { nowMs() - it >= CONNECTION_HELD_MS } == true
                if (held) reconnectAttempts = -1
                teardownTransportLocked()
                // Quietly: a launch already sent may still start on the TV.
                _state.update {
                    it.launchLost(reason)
                    it.copy(isReconnecting = true, isConnecting = false, launch = null, playsChannels = null)
                }
                reconnectJob = scope.launch {
                    try {
                        while (reconnectAttempts < MAX_RECONNECT_ATTEMPTS) {
                            val attempt = ++reconnectAttempts
                            // Each attempt goes by what the network says of the TV by then.
                            browser.resolveAgain(target)
                            delay(attempt.coerceAtMost(4) * 1_000L)
                            if (suppressReconnect) return@launch
                            val reconnected = connectionMutex.withLock {
                                if (session != null) return@launch
                                try {
                                    // Still passive if the user never engaged, and picked or not as before.
                                    reopenSessionLocked(target, passive = sessionIsAutoResumed)
                                    // The TV can hang up before this job has ended.
                                    reconnectJob = null
                                    true
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (t: Throwable) {
                                    Log.w(TAG, "SiloCast reconnect attempt $attempt failed", t)
                                    false
                                }
                            }
                            if (reconnected) {
                                Log.i(TAG, "SiloCast reconnected to ${target.name} (attempt $attempt)")
                                return@launch
                            }
                        }
                        Log.w(TAG, "SiloCast reconnect exhausted: ${reason.english()}")
                        closeConnection()
                        _state.update { it.copy(error = reason) }
                    } finally {
                        // A stale job's cleanup must not null out a newer
                        // job's handle.
                        if (reconnectJob === kotlin.coroutines.coroutineContext[Job]) reconnectJob = null
                    }
                }
            }
        }
    }

    /**
     * The lost [target] where it was. Or else where the network shows it now: its app may have started again, or
     * listen on another port since it plays. Something else under its ID gets nothing while it is still there.
     */
    private suspend fun reopenSessionLocked(target: SiloCastTarget, passive: Boolean) {
        try {
            openSessionLocked(target, passive)
        } catch (e: IOException) {
            val moved = _state.value.targets.firstOrNull { it.deviceId == target.deviceId && it.transport == target.transport }
            if (moved == null || moved.isAt(target) || moved.serverId != target.serverId) throw e
            openSessionLocked(moved.copy(isPicked = target.isPicked), passive)
        }
    }

    private fun cancelReconnect() {
        reconnectJob?.cancel()
        reconnectJob = null
        if (_state.value.isReconnecting) {
            _state.update { it.copy(isReconnecting = false) }
        }
    }

    /** Lets go of an auto-resumed session without forgetting the persisted
     *  target, so a later foreground probe may still resume. */
    private fun quietDisconnect(expected: SiloCastConnection? = session) {
        val closing = expected ?: return
        val generation = intentGeneration.get()
        scope.launch {
            connectionMutex.withLock {
                if (session !== closing || !sessionIsAutoResumed || _state.value.launch != null ||
                    generation != intentGeneration.get()
                ) return@withLock
                suppressReconnect = true
                runCatching { send(SiloCastMessage.Close()) }
                closeKeepingPendingLaunch()
            }
        }
    }

    // A new Play publishes its launch before it acquires the connection
    // mutex, even while a previous transport is still writing its goodbye.
    private fun closeKeepingPendingLaunch() {
        teardownTransportLocked()
        sessionIsAutoResumed = false
        clearSessionState(keepPendingLaunch = true)
    }

    private suspend fun handleMessage(source: SiloCastConnection, message: SiloCastMessage) {
        val errorBeforeMessage = lastMessageError
        // Heartbeats can fall between an error and the goodbye it explains. A
        // reply to a control (not ready, failed, rate limited) never explains
        // one.
        if (message !is SiloCastMessage.Ping && message !is SiloCastMessage.Pong) {
            lastMessageError = (message as? SiloCastMessage.Error)?.error
                ?.takeIf { it.code !in CONTROL_REPLY_ERRORS }
                ?.message
        }
        when (message) {
            is SiloCastMessage.Hello -> {
                val expected = _state.value.connectedTarget ?: return
                if (message.hello.role != SiloCastPeerRole.Tv || message.hello.deviceId != expected.deviceId) {
                    suppressReconnect = true
                    val failure = SiloCastFailure(CommonR.string.cast_remote_error_connectionFailed)
                    negotiatedVersion.completeExceptionally(failure)
                    val visible = _state.value
                    if (!visible.isAutoResuming || remoteScreenVisible) {
                        visible.launch?.let { failLaunch(failure.text, it.id) }
                        _state.update { if (it.connectedTarget == expected) it.copy(error = failure.text) else it }
                    }
                    throw failure
                }
                val version = SiloCastProtocol.negotiatedVersion(message.hello.supportedVersions)
                    ?: error("Remote Control protocol is not compatible.")
                // Before the version: a launch waiting on it reads the features next.
                tvFeatures = message.hello.features.orEmpty().toSet()
                _state.update {
                    it.copy(
                        volumeMuteOnly = SiloCastFeature.VolumeMuteOnly in tvFeatures,
                        noPlaybackSpeed = SiloCastFeature.NoPlaybackSpeed in tvFeatures,
                        playsChannels = SiloCastFeature.LiveTv in tvFeatures,
                    )
                }
                negotiatedVersion.complete(version)
                controlTransport?.takeIf { it.connection === source }?.greetedAtMs = nowMs()
                // The user may have engaged before the TV's hello arrived.
                sendPresenceIfEngaged()
            }
            is SiloCastMessage.HandoffChallenge -> {
                pendingHandoff?.takeIf { message.handoffChallenge.requestId == it.requestId }?.let {
                    it.handoffChallenge.complete(message.handoffChallenge)
                }
            }
            is SiloCastMessage.HandoffReady -> {
                pendingHandoff?.takeIf { message.handoffReady.requestId == it.requestId }?.let {
                    it.handoffReady.complete(message.handoffReady)
                }
            }
            is SiloCastMessage.HandoffCancel -> {
                val cancel = message.handoffCancel
                val cancelled = CancelledOnTv.takeIf { cancel.reason == SiloCastHandoffCancelReason.ControllerCancelled }
                // The TV said that it is ready, which this phone may still be taking in, and changed its mind.
                val offer = lastOffer?.takeIf {
                    it.first == cancel.requestId && pendingHandoff?.takeIf { now -> now.requestId == cancel.requestId }?.handoffReady?.isCompleted != false
                }
                if (offer != null) {
                    answersCancelledLaunch = _state.value.launch?.let { it.id == offer.second && it.isSent } == true
                    failLaunch(
                        cancelled ?: cancel.message?.let(SiloCastText::Verbatim) ?: SiloCastText.Res(CommonR.string.cast_remote_error_setupCancelled),
                        offer.second,
                    )
                }
                pendingHandoff?.takeIf { cancel.requestId == it.requestId }?.let {
                    val error = SiloCastHandoffRefusal(
                        reason = cancel.reason,
                        nowPlaying = cancel.nowPlaying,
                        text = cancelled ?: cancel.message?.let { message ->
                            when (cancel.reason) {
                                SiloCastHandoffCancelReason.HandoffFailed, SiloCastHandoffCancelReason.ServerUnreachable ->
                                    tvErrorText(message, _state.value.connectedTarget?.isRoku == true, it.serverUrl)
                                else -> SiloCastText.Verbatim(message)
                            }
                        } ?: SiloCastText.Res(CommonR.string.cast_remote_error_setupCancelled),
                    )
                    it.handoffChallenge.completeExceptionally(error)
                    it.handoffReady.completeExceptionally(error)
                }
            }
            is SiloCastMessage.CommandReceipt -> {
                val receipt = message.commandReceipt
                synchronized(volumeStateLock) {
                    if (controlTransport?.connection !== source || _state.value.connectedTarget == null) return
                    val name = pendingReceipts.entries.firstOrNull { it.value.id == receipt.commandId }?.key ?: return
                    val request = pendingReceipts.remove(name) ?: return
                    if (receipt.accepted) return
                    if (request.launchId != null && request.launchId != _state.value.launch?.id) return
                    if (name == SiloCastControlCommand.ContextAction && request.launchId == null &&
                        lastReported?.contextActions?.none { it.id == request.action } != false
                    ) return
                    val report = lastReported
                    when (name) {
                        SiloCastControlCommand.Play -> clock.rejectPlayPause()
                        SiloCastControlCommand.Seek -> clock.rejectSeek()
                        SiloCastControlCommand.SetVolume -> volumeReconciler.clear()
                        SiloCastControlCommand.SetMuted -> volumeReconciler.clearMute()
                        SiloCastControlCommand.SetSubtitleSyncMs -> feedback.rejectDelay()
                        SiloCastControlCommand.ContextAction -> feedback.rejectAction()
                    }
                    val error = SiloCastText.Res(CommonR.string.cast_remote_error_unavailable)
                    if (request.launchId != null) failLaunch(error, request.launchId)
                    _state.update { state ->
                        val restored = when (name) {
                            SiloCastControlCommand.SetVolume -> state.playbackState?.let {
                                it.copy(volume = report?.volume ?: it.volume, isMuted = report?.isMuted ?: it.isMuted)
                            }
                            SiloCastControlCommand.SetMuted -> state.playbackState?.let {
                                it.copy(isMuted = report?.isMuted ?: it.isMuted)
                            }
                            SiloCastControlCommand.SetSubtitleSyncMs -> state.playbackState?.copy(subtitleSyncMs = report?.subtitleSyncMs)
                            else -> state.playbackState
                        }
                        state.copy(isPlaying = clock.isPlaying(nowMs()), playbackState = restored, error = error)
                    }
                }
            }
            is SiloCastMessage.State -> {
                synchronized(volumeStateLock) {
                    if (controlTransport?.connection !== source || _state.value.connectedTarget == null) return
                    if (!feedback.accept(message.state.revision)) return
                }
                val isIdle = message.state.isIdle
                if (sessionIsAutoResumed && isIdle && !remoteScreenVisible) {
                    // The user never engaged with this silently-resumed
                    // session; holding it open against an idle TV would flip
                    // the TV into standby takeover — let go quietly.
                    quietDisconnect(source)
                    return
                }
                val now = nowMs()
                var started = false
                var failed = false
                var applied = false
                var heldError: SiloCastText? = null
                synchronized(volumeStateLock) {
                    if (controlTransport?.connection !== source || _state.value.connectedTarget == null) return
                    val incoming = message.state.copy(contextActions = message.state.contextActions?.offered())
                    if (lastReported?.sessionId != incoming.sessionId || lastReported?.contentId != incoming.contentId) {
                        volumeReconciler.clear()
                        pendingReceipts.clear()
                        feedback.reset(transportChanged = false)
                    }
                    if (lastReported?.selectedSubtitleTrackId != incoming.selectedSubtitleTrackId) {
                        feedback.rejectDelay()
                        pendingReceipts.remove(SiloCastControlCommand.SetSubtitleSyncMs)
                    }
                    lastReported = incoming
                    if (incoming.sessionId != null) lastPlayed = incoming
                    val next = if (isIdle) {
                        volumeReconciler.clear()
                        incoming
                    } else {
                        incoming.copy(
                            subtitleSyncMs = feedback.delay(incoming.subtitleSyncMs, now),
                            volume = volumeReconciler.reconcile(incoming.volume, now),
                            isMuted = volumeReconciler.reconcileMuted(incoming.isMuted, now),
                        )
                    }
                    clock.ingest(next, now)
                    val playing = clock.isPlaying(now)
                    _state.update {
                        // A frame from a TV the user just disconnected from:
                        // its socket closes moments after the state is cleared,
                        // and must not bring the session back in between.
                        applied = it.connectedTarget != null
                        if (!applied) return@update it
                        val launch = it.launch
                        val pending = launch?.reconcile(next)
                        val finished = launch != null && pending == null
                        failed = finished && !next.error.isNullOrBlank()
                        started = finished && !failed
                        if (finished) {
                            launch?.channel?.end(
                                if (failed) SiloCastChannelOutcome.Refused(SiloCastText.Verbatim(next.error.orEmpty())) else SiloCastChannelOutcome.Playing,
                            )
                        }
                        heldError = it.error.takeIf { now < errorStaysUntilMs }
                        it.copy(
                            playbackState = next,
                            isPlaying = playing,
                            error = heldError,
                            isAutoResuming = if (!isIdle) false else it.isAutoResuming,
                            launch = pending,
                        )
                    }
                }
                if (!applied) return
                heldError?.let(::clearWhenItsTimeIsUp)
                if (failed) _launchFeedback.tryEmit(SiloCastLaunchFeedback.Failed)
                if (started) _launchFeedback.tryEmit(SiloCastLaunchFeedback.Started)
            }
            is SiloCastMessage.Error -> {
                val launch = _state.value.launch
                val channelLaunch = launch?.takeIf { it.channel != null }
                if (sessionIsAutoResumed && !remoteScreenVisible) {
                    quietDisconnect()
                } else if (answersCancelledLaunch && message.error.code in LATE_LAUNCH_ERRORS) {
                    // The viewer knows already that it was cancelled.
                    answersCancelledLaunch = false
                } else if (launch != null && !launch.isSent && message.error.code in LAUNCH_ERRORS) {
                    // About a launch before this one, whose own answer to its offer is `handoff_cancel`.
                    launch.channel?.earlierMayPlay = false
                } else if (channelLaunch?.isSent == true && message.error.code !in CONTROL_ONLY_ERRORS) {
                    failLaunch(
                        when (message.error.code) {
                            SiloCastChannelError.Unavailable -> SiloCastText.Res(CommonR.string.tv_live_refused_unsupported_title)
                            SiloCastChannelError.StreamLimit -> SiloCastText.Res(CommonR.string.tv_live_refused_limit_title)
                            else -> SiloCastText.Verbatim(message.error.message)
                        },
                        channelLaunch.id,
                    )
                } else if (_state.value.launch?.isSent == true && (message.error.code !in CONTROL_REPLY_ERRORS || _state.value.launch?.isNextEpisode == true)) {
                    failLaunch(SiloCastText.Verbatim(message.error.message))
                } else {
                    // A reply to a control pressed mid-launch, or an error the
                    // launch's own handoff will surface, does not end it.
                    _state.update {
                        if (it.connectedTarget == null) it else it.copy(error = SiloCastText.Verbatim(message.error.message))
                    }
                }
            }
            is SiloCastMessage.Ping -> send(SiloCastMessage.Pong())
            is SiloCastMessage.Pong -> missedHeartbeats = 0
            is SiloCastMessage.Close -> {
                // The TV ended the session deliberately. An older TV only does
                // that for a takeover or Disconnect, so the phone forgets it and
                // never silently reattaches; a TV that keeps several controllers
                // says why (see SiloCastClosePolicy). A close that forgets the
                // TV closes the remote with a notice ([endedByTv]); otherwise
                // the remote keeps showing any error the TV sent just before.
                Log.i(TAG, "SiloCast close from TV reason=${message.reason ?: "none"}")
                val roku = _state.value.connectedTarget?.takeIf { it.isRoku }
                if (roku != null && message.reason == SiloCastCloseReason.TvDisconnected) {
                    // A Roku says this when its Silo app stops listening (it has
                    // no Disconnect of its own): keep it remembered, and say how
                    // to come back, since a phone can't open the app.
                    suppressReconnect = true
                    closeConnection()
                    _state.update { it.copy(error = openSiloOnRokuMessage(roku)) }
                    return
                }
                when (val response = SiloCastClosePolicy.response(message.reason, SiloCastFeature.MultiController in tvFeatures)) {
                    // Closing the socket ends the read loop, whose finally
                    // block starts the reconnect.
                    SiloCastCloseResponse.Reconnect -> runCatching { session?.close() }
                    is SiloCastCloseResponse.LetGo -> {
                        val ended = _state.value
                        // Only a close that forgets the TV ends the session for
                        // the user (the TV's viewer took control back or pressed
                        // Disconnect, or an older TV let go). The others (full,
                        // refused, an unused profile handed back) keep the
                        // remote up on the TV's error, as silo-apple does. A
                        // newer connection from this phone taking over, or a
                        // silent auto-resume nobody has opened the remote on,
                        // ends quietly.
                        val unseenAutoResume = !remoteScreenVisible &&
                            (sessionIsAutoResumed || ended.isAutoResuming)
                        val endedForUser = response.forgetTarget &&
                            message.reason != SiloCastCloseReason.Replaced &&
                            !unseenAutoResume
                        suppressReconnect = true
                        // Like the user's Disconnect, so a connect or launch
                        // still saving this TV can't bring it back.
                        if (response.forgetTarget) forgetLastTarget()
                        closeConnection()
                        if (endedForUser) {
                            // The notice says what happened. No report will take an older error away.
                            _state.update { if (it.connectedTarget == null) it.copy(error = null) else it }
                            // An older TV's refusal comes as an error just before
                            // its goodbye and says more. A TV hands control back
                            // with no error, so one before `tv_disconnected`
                            // answered an earlier control.
                            val refusal = errorBeforeMessage
                                ?.takeIf { message.reason != SiloCastCloseReason.TvDisconnected }
                            _endedByTv.tryEmit(
                                refusal?.let(SiloCastText::Verbatim)
                                    ?: ended.connectedTarget?.name?.let { SiloCastText.Res(CommonR.string.cast_remote_endedByTv, it) }
                                    ?: SiloCastText.Res(CommonR.string.cast_remote_endedByTvUnnamed),
                            )
                        }
                    }
                }
            }
            else -> Unit
        }
    }

    /** [isWanted] is asked right before the write, which may have waited behind another frame. False when it said no. */
    private suspend fun send(
        message: SiloCastMessage,
        over: SiloCastConnection? = session,
        isWanted: suspend () -> Boolean = { true },
    ): Boolean {
        val connection = over ?: throw SiloCastFailure(CommonR.string.cast_remote_error_notConnected)
        val payload = json.encodeToString(SiloCastMessage.serializer(), message).encodeToByteArray()
        return sendMutex.withLock {
            val wanted = isWanted()
            if (wanted) withContext(Dispatchers.IO) { connection.writeFrame(payload) }
            wanted
        }
    }

    private suspend fun sendControl(queued: QueuedControlCommand) {
        val payload = json.encodeToString(
            SiloCastMessage.serializer(),
            SiloCastMessage.Control(queued.command),
        ).encodeToByteArray()
        sendMutex.withLock {
            // Recheck after waiting behind any in-flight frame. A teardown can
            // invalidate the token meanwhile; if it happens after this check,
            // the captured old connection is still the only one we can touch.
            if (controlTransport !== queued.transport) return@withLock
            if (queued.launchId != null && queued.launchId != _state.value.launch?.id) return@withLock
            withContext(Dispatchers.IO) { queued.transport.connection.writeFrame(payload) }
        }
    }

    private suspend fun closeConnection() = connectionMutex.withLock { closeConnectionLocked() }

    /** Tears the transport down but keeps the connected-target/playback state
     *  fields, so a reconnect renders continuity instead of a blank remote. */
    private fun teardownTransportLocked() {
        // Invalidate queued controls before closing or replacing the stream.
        synchronized(volumeStateLock) {
            controlTransport = null
            lastReported = null
            feedback.reset()
            pendingReceipts.clear()
            clock.rejectSeek()
            clock.rejectPlayPause()
            // Requests queued for this socket can no longer be acknowledged.
            // Let the replacement session's first state become authoritative.
            volumeReconciler.clear()
        }
        runCatching { session?.close() }
        session = null
        readJob?.cancel()
        readJob = null
        heartbeatJob?.cancel()
        heartbeatJob = null
        pendingHandoff?.cancel()
        pendingHandoff = null
        answersCancelledLaunch = false
        negotiatedVersion.cancel()
        tvFeatures = emptySet()
        // An error from this stream says nothing about the next one's goodbye.
        lastMessageError = null
    }

    private fun closeConnectionLocked(launchId: String? = null, keepPendingLaunch: Boolean = false) {
        teardownTransportLocked()
        sessionIsAutoResumed = false
        clearSessionState(launchId, keepPendingLaunch)
    }

    /** Resets what the UI shows of a session; the transport is torn down separately. */
    private fun clearSessionState(launchId: String? = null, keepPendingLaunch: Boolean = false) {
        synchronized(volumeStateLock) {
            lastPlayed = null
            pendingReceipts.clear()
            volumeReconciler.clear()
            errorStaysUntilMs = 0L
            _state.update {
                // A Play that only waits for its TV at another address goes on.
                val kept = it.launch?.takeIf { pending -> keepPendingLaunch || pending.id == launchId }
                if (kept == null) it.launchLost(SiloCastText.Res(CommonR.string.cast_remote_error_lostTv))
                (it.pendingReplace?.play as? SiloCastPlay.Channel)?.end(SiloCastChannelOutcome.Dropped)
                it.copy(
                    connectedTarget = null,
                    playbackState = null,
                    isPlaying = false,
                    isConnecting = false,
                    connectingDeviceId = null,
                    isReconnecting = false,
                    isAutoResuming = false,
                    launch = kept,
                    pendingReplace = null,
                    volumeMuteOnly = false,
                    noPlaybackSpeed = false,
                    playsChannels = null,
                )
            }
        }
    }

    fun close() {
        browser.stop()
        cancelReconnect()
        cancelAutoResumeProbe()
        closeConnectionLocked()
        controlCommands.close()
        scope.cancel()
    }

    /**
     * Convert a timeout into an ordinary failure so the UI gets a useful error;
     * genuine cancellation remains cancellation and is handled by the launch
     * owner without being mistaken for a timeout.
     */
    private suspend fun <T> awaitHandoffStep(timeoutMs: Long, @StringRes timeoutMessage: Int, block: suspend () -> T): T =
        try {
            withTimeout(timeoutMs) { block() }
        } catch (e: TimeoutCancellationException) {
            throw SiloCastFailure(timeoutMessage)
        }

    private fun nowMs(): Long = android.os.SystemClock.elapsedRealtime()

    private data class PendingHandoff(
        val requestId: String,
        val serverUrl: String,
        val handoffChallenge: CompletableDeferred<SiloCastHandoffChallenge> = CompletableDeferred(),
        val handoffReady: CompletableDeferred<SiloCastHandoffReady> = CompletableDeferred(),
    ) {
        fun cancel() {
            handoffChallenge.cancel()
            handoffReady.cancel()
        }
    }

    private fun AuthScopeSnapshot.withProfile(profileId: String) = copy(profileId = profileId)

    /** The deployment identity verified for this server, sent so peers on another of its addresses match. */
    private val ServerEntry.deploymentIdentity: String?
        get() = verifiedServerId?.trim()?.takeIf { it.isNotEmpty() }

    /** The TV turned a handoff down with `handoff_cancel`; [reason] is a [SiloCastHandoffCancelReason]. */
    private class SiloCastHandoffRefusal(
        val reason: String,
        val nowPlaying: SiloCastNowPlayingSummary?,
        text: SiloCastText,
    ) : SiloCastFailure(text)

    /** A TV the viewer did not pick asks for a sign-in. */
    private class SiloCastUnpickedTv : SiloCastFailure(CommonR.string.cast_remote_error_codeUnverified)

    private fun <T> ApiResult<T>.successOrThrow(): T = when (this) {
        is ApiResult.Success -> data
        is ApiResult.Error -> throw if (message.isBlank()) {
            SiloCastFailure(SiloCastText.Res(CommonR.string.cast_remote_error_serverHttp, code))
        } else {
            // Shown in the app language; the TV gets the server's own text.
            SiloCastFailure(SiloCastText.Verbatim(message), english = detail)
        }
        // The exception's own message can name the server's address.
        is ApiResult.NetworkError -> throw SiloCastFailure(
            SiloCastText.Res(if (isTimeout) CommonR.string.catalog_error_timeout else CommonR.string.catalog_error_network),
            cause = exception,
        )
    }

    private companion object {
        const val TAG = "SiloCastController"
        const val CONNECT_TIMEOUT_MS = 5_000
        const val VERSION_TIMEOUT_MS = 5_000L

        /** More than two addresses of a TV take to fail. */
        const val CHOSEN_TIMEOUT_MS = 20_000L
        const val CHALLENGE_TIMEOUT_MS = 15_000L
        const val READY_TIMEOUT_MS = 35_000L
        const val ROKU_TRACKS_DETAIL_WAIT_MS = 5_000L
        const val LAUNCH_START_TIMEOUT_MS = 30_000L

        /** Longer than a TV waits before it gives up. */
        const val CHANNEL_START_TIMEOUT_MS = 90_000L
        /** TV errors that answer a control command rather than a launch. */
        val CONTROL_REPLY_ERRORS = setOf("player_not_ready", "command_failed", "rate_limited")

        /** Those that answer a launch, and never its offer. */
        val LAUNCH_ERRORS = setOf(SiloCastCloseReason.LaunchTimeout, SiloCastChannelError.Unavailable, SiloCastChannelError.StreamLimit)

        /** Those with which a TV turns down a launch that comes after it took the offer back. */
        val LATE_LAUNCH_ERRORS = LAUNCH_ERRORS + setOf("handoff_required", SiloCastHandoffCancelReason.LaunchPending, "launch_failed")

        /** Those that never answer the launch of a channel. */
        val CONTROL_ONLY_ERRORS = setOf("command_failed", "rate_limited")
        const val HEARTBEAT_INTERVAL_MS = 3_000L
        const val MAX_MISSED_HEARTBEATS = 3
        const val MAX_RECONNECT_ATTEMPTS = 5
        const val CONNECTION_HELD_MS = 5_000L
        const val ERROR_SHOWN_MS = 5_000L
        const val AUTO_RESUME_SCAN_MS = 4_000L
        const val AUTO_RESUME_CONFIRM_TIMEOUT_MS = 6_000L
        const val FOLLOW_SCAN_MS = 6_000L
        const val FOLLOW_CONFIRM_MS = 6_000L
        const val VOLUME_STEPS = 16.0
        const val SILENT_VOLUME = 0.001
    }
}
