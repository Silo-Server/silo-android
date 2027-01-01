package org.siloserver.silo.android.ui.screens.player

import org.siloserver.silo.common.remote.RemoteDevices
import org.siloserver.silo.common.remote.RemotePlayer
import org.siloserver.silo.common.remote.Bind
import org.siloserver.silo.common.remote.RemoteEngine
import org.siloserver.silo.common.remote.RemotePlayerBinding
import org.siloserver.silo.common.remote.RemoteOutput
import org.siloserver.silo.common.remote.activeRooms
import org.siloserver.silo.common.remote.isPlayingInGroup
import org.siloserver.silo.common.remote.isCueing

import org.siloserver.silo.common.player.watchparty.WatchPartyOverlay
import org.siloserver.silo.common.i18n.uiText
import org.siloserver.silo.common.i18n.text
import android.app.Activity
import android.content.ComponentName
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.stringResourceWithNames
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toComposeIntRect
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.app.PictureInPictureModeChangedInfo
import androidx.core.util.Consumer
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.withResumed
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import org.siloserver.silo.common.player.PlayWhenReadyReconciliationGate
import org.siloserver.silo.common.player.reportsOwnPlayWhenReady
import org.siloserver.silo.android.ui.components.rememberVideoSeekIntervals
import org.siloserver.silo.android.cast.GOOGLE_CAST_LEGACY_SEEK_INTERVALS
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import org.siloserver.silo.common.player.ActivePlayerHolder
import org.siloserver.silo.common.player.VideoSeekRouter
import org.siloserver.silo.common.player.timelineOffsetMs
import org.siloserver.silo.common.player.streamMayTakeLocalRoute
import org.siloserver.silo.common.player.AudioCapabilityManager
import org.siloserver.silo.common.player.SiloPlaybackService
import org.siloserver.silo.common.player.clearFailedSessionStream
import org.siloserver.silo.common.player.stopSessionPlayerOnScreenExit
import org.siloserver.silo.common.player.DisplayHdrProbe
import org.siloserver.silo.common.player.playbackDisplayId
import org.siloserver.silo.common.player.plannedVideoRouteFor
import org.siloserver.silo.common.player.PlaybackCapabilityDetector
import org.siloserver.silo.common.player.PlaybackPreflightListener
import org.siloserver.silo.common.player.PlaybackSpeedAudioPolicy
import org.siloserver.silo.common.player.DecodedAudioRemountEffect
import org.siloserver.silo.common.player.TrackSelectionSettle
import org.siloserver.silo.common.player.PlayerErrorMountAttribution
import org.siloserver.silo.common.player.playerErrorMountAttribution
import org.siloserver.silo.common.player.RefreshRateMatcher
import org.siloserver.silo.common.player.rememberPlayerSpinnerVisible
import org.siloserver.silo.common.player.SessionState
import org.siloserver.silo.common.livetv.ChannelCaptionPane
import org.siloserver.silo.common.livetv.LocalChannelCaptionPane
import org.siloserver.silo.common.livetv.LocalLiveControlsReachPx
import org.siloserver.silo.common.player.SubtitleFontsNotice
import org.siloserver.silo.common.player.SubtitleManager
import org.siloserver.silo.common.player.subtitle.liveCueTracks
import org.siloserver.silo.common.player.videoPlayerViewport
import org.siloserver.silo.common.player.VideoPlayerMediaSpec
import org.siloserver.silo.common.player.plannedProgressiveBitrateBps
import org.siloserver.silo.common.player.subtitlesForVideoMediaMount
import org.siloserver.silo.common.player.mountedPlaybackKey
import org.siloserver.silo.common.player.updatedVideoDecoderCounters
import org.siloserver.silo.common.player.renderedVideoFrames
import org.siloserver.silo.common.player.VideoPlaybackAnalyticsListener
import org.siloserver.silo.common.player.videoMountToken
import org.siloserver.silo.common.player.validatedColorRangeFallback
import org.siloserver.silo.common.pip.SiloPictureInPictureCoordinator
import org.siloserver.silo.common.pip.SiloPictureInPicturePlaybackState
import org.siloserver.silo.common.pip.SiloPictureInPictureSurface
import org.siloserver.silo.common.settings.LetterboxExpansion
import org.siloserver.silo.common.player.backend.VideoPlaybackBackendFactory
import org.siloserver.silo.common.player.video.MountedAudioTrack
import org.siloserver.silo.common.player.video.mountedAudioTracks
import org.siloserver.silo.common.player.video.selectedMountedAudioOrdinal
import org.siloserver.silo.common.player.video.PlaybackStartupStallDetector
import org.siloserver.silo.common.player.video.PlaybackRuntimeCorrectionMetrics
import org.siloserver.silo.common.player.video.PostResumeVideoStallDetector
import org.siloserver.silo.common.player.holdsOwnStream
import org.siloserver.silo.common.player.isSubtitleSelected
import org.siloserver.silo.common.player.renderableMountedTextTracks
import org.siloserver.silo.common.player.isSubtitleSelectionApplied
import org.siloserver.silo.common.player.video.VideoPlayerTrackEntry
import org.siloserver.silo.model.playback.PlaybackExecutionPlan
import org.siloserver.silo.model.playback.PlayerSubtitleInfo
import org.siloserver.silo.model.playback.SubtitleIdentity
import org.siloserver.silo.model.playback.executableMedia3ClientTransformations
import org.siloserver.silo.model.playback.activeOriginalHttpClaims
import org.siloserver.silo.model.watchtogether.MemberRole
import org.siloserver.silo.model.watchtogether.RoomPlaybackState
import org.siloserver.silo.model.watchtogether.SetSelectionRequest
import org.siloserver.silo.android.cast.SiloCastState
import org.siloserver.silo.common.player.watchparty.IssuedSeekTracker
import org.siloserver.silo.common.player.watchparty.WatchPartyPlayback
import org.siloserver.silo.common.player.watchparty.localizedWatchPartyNotice
import org.siloserver.silo.android.ui.screens.watchparty.WatchPartyHandoff
import org.siloserver.silo.android.ui.screens.watchparty.WatchPartyPanelSheet
import org.siloserver.silo.android.ui.screens.watchparty.formatWatchPartyNames
import org.siloserver.silo.android.ui.screens.watchparty.rememberWatchPartyReconnectNotice
import org.siloserver.silo.android.ui.screens.watchparty.watchPartyLeftBehindNames
import org.siloserver.silo.android.ui.screens.watchparty.watchPartyWaitingNames
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.repository.WatchTogetherRepository
import org.siloserver.silo.watchtogether.RoomSession
import org.siloserver.silo.watchtogether.WatchPartyAvailability
import org.siloserver.silo.watchtogether.WatchPartyAvailabilityRepository
import org.siloserver.silo.watchtogether.watchPartyEligibility
import org.siloserver.silo.watchtogether.watchPartyErrorText
import org.siloserver.silo.watchtogether.watchPartyInviteUrl
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.saveable.rememberSaveable
import com.google.common.util.concurrent.MoreExecutors
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.siloserver.silo.android.cast.SiloCastButton
import org.siloserver.silo.android.cast.SiloCastOverlay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.roundToInt
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinViewModel
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.TextButton
import androidx.compose.foundation.layout.Row
import androidx.compose.ui.unit.sp

private const val TAG = "PlayerScreen"

/** See the TV screen's copy: a capability change waits this long before track
 *  presets are re-applied, so a sink being rebuilt is not asked to reselect. */
private const val TrackSelectionSettleMs = 1_500L

internal fun shouldClearPlaybackOnControllerDispose(isChangingConfigurations: Boolean): Boolean =
    !isChangingConfigurations

/** A Watch Party player never casts: it sees no Cast session at all. */
private val NoCastInWatchParty = SiloCastState()

/** How long a Watch Party player waits for its room before giving up. */
private const val ROOM_PRESENCE_TIMEOUT_MS = 5_000L

/** How long a one-time room event ("The party kept playing") stays on screen. */
private const val ROOM_EVENT_NOTICE_MS = 4_000L

/** Room position samples: fresh enough that drift decisions (0.35 s deadband) are not skewed. */
private const val ROOM_ENGINE_SAMPLE_MS = 100L

@Composable
private fun PlayerClockScope(
    viewModel: PlayerViewModel,
    content: @Composable (PlaybackClock) -> Unit,
) {
    val clock by viewModel.playbackClock.collectAsState()
    content(clock)
}

// Scheduled audio overrides run on the renderer. A delayed controller
// snapshot can still name the previous track and undo a confirmed switch.
// Only the renderer supplies a mount token. Other playback keeps using the
// controller, including backends without a local ExoPlayer.
@androidx.annotation.OptIn(UnstableApi::class)
internal fun publishMobileAudioSnapshot(
    tracks: Tracks,
    channelMount: Long?,
    rendererMount: Long?,
    publish: (List<MountedAudioTrack>, Int?) -> Unit,
) {
    if (channelMount != rendererMount) return
    publish(mountedAudioTracks(tracks), selectedMountedAudioOrdinal(tracks))
}

private fun media3TextTrackSnapshotKey(tracks: androidx.media3.common.Tracks): String? {
    val textGroups = tracks.groups.filter {
        it.type == androidx.media3.common.C.TRACK_TYPE_TEXT
    }
    if (textGroups.isEmpty()) return null
    return textGroups.mapIndexed { groupIndex, group ->
        buildString {
            append(groupIndex)
            val mediaTrackGroup = group.mediaTrackGroup
            for (trackIndex in 0 until mediaTrackGroup.length) {
                val format = mediaTrackGroup.getFormat(trackIndex)
                append('|')
                append(format.id.orEmpty())
                append(':')
                append(format.label.orEmpty())
                append(':')
                append(format.language.orEmpty())
                append(':')
                append(format.sampleMimeType.orEmpty())
                append(':')
                append(format.codecs.orEmpty())
                append(':')
                append(format.selectionFlags)
                append(':')
                append(format.roleFlags)
            }
        }
    }.joinToString(separator = ";")
}

private fun SubtitleIdentity.requiresMountedMobileSelection(): Boolean =
    this is SubtitleIdentity.ServerSidecar ||
        this is SubtitleIdentity.LocalMedia3 ||
        this is SubtitleIdentity.Downloaded ||
        this is SubtitleIdentity.Embedded

/**
 * Full-screen video player screen.
 *
 * The actual ExoPlayer lives inside [SiloPlaybackService]; this screen
 * drives it via a [MediaController] so the system sees a single session
 * (lock-screen controls, Assistant, headset buttons). The controls overlay
 * is [PlayerOverlay].
 *
 * @param contentId The content ID to play (passed via navigation argument)
 * @param initialFileId Optional file from the detail screen
 * @param initialVersionChosen The viewer picked [initialFileId]'s version, so the start pins it
 * @param initialQuality Optional explicit playback-quality ceiling from a deep link
 * @param initialAudioTrackIndex Optional explicit audio selection from the detail screen
 * @param initialSubtitleTrackIndex Optional explicit subtitle selection from the detail screen
 * @param resumePositionOverride Optional start position supplied by the launcher
 * @param onClose leaves the player the way Back does
 * @param onOpenPartyHub replaces the player with the Watch Party hub
 * @param onOpenPartyLobby replaces the player with this party's lobby
 */
@androidx.annotation.OptIn(UnstableApi::class)
@Composable
fun PlayerScreen(
    remotePlayback: org.siloserver.silo.network.apiv2.RemoteStart? = null,
    contentId: String,
    libraryId: Int? = null,
    initialFileId: Int? = null,
    initialVersionChosen: Boolean = false,
    /** The viewer's choice between the copy saved on this device and the stream; null when not asked. */
    source: PlaySource? = null,
    initialQuality: String? = null,
    initialAudioTrackIndex: Int? = null,
    initialSubtitleTrackIndex: Int? = null,
    resumePositionOverride: Double? = null,
    // Watch Party room id, present when this player was launched into a
    // party. When set, a WatchPartyPlayback binds this player to the room and
    // the room's playback context, not the route, decides what plays.
    roomId: String? = null,
    // The running shuffle this item is a pick of (see PlayerViewModel.attachShuffle).
    shuffleId: String? = null,
    // Live TV: this player plays one program of a channel. The channel screen
    // mounts one player per program and decides what follows it.
    channel: MobileChannelPlayback? = null,
    onClose: () -> Unit,
    onOpenPartyHub: () -> Unit,
    onOpenPartyLobby: (roomId: String) -> Unit,
    viewModel: PlayerViewModel = koinViewModel(),
) {
    val context = LocalContext.current
    val strings = LocalResources.current
    val activity = context as? Activity
    val density = LocalDensity.current
    val tabletopPosture = rememberTabletopPlayerPosture(activity)
    val lifecycleOwner = LocalLifecycleOwner.current
    val activePlayerHolder: ActivePlayerHolder = koinInject()
    val videoSeekRouter: VideoSeekRouter = koinInject()
    val pictureInPictureCoordinator: SiloPictureInPictureCoordinator = koinInject()
    val playerSettingsStore: org.siloserver.silo.common.settings.PlayerSettingsStore = koinInject()
    val uiState by viewModel.presentationState.collectAsState()
    val sessionState by viewModel.sessionState.collectAsState()
    val pictureInPictureEnabled by playerSettingsStore.pictureInPictureEnabledFlow.collectAsState(initial = true)
    val isInPictureInPictureMode by pictureInPictureCoordinator.isInPictureInPictureMode.collectAsState()
    // Picture in picture and the background show no pills, so a buffering
    // pill waits there with its timer frozen, as behind a higher-priority pill.
    DisposableEffect(lifecycleOwner, isInPictureInPictureMode) {
        fun report() = viewModel.onPlayerViewHiddenChanged(
            isInPictureInPictureMode ||
                !lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED),
        )
        val observer = LifecycleEventObserver { _, _ -> report() }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val startupStallDetector = remember { PlaybackStartupStallDetector() }
    val postResumeStallDetector = remember { PostResumeVideoStallDetector() }
    var playerViewRef by remember { mutableStateOf<PlayerView?>(null) }
    val channelControlsReachPx = if (channel != null) LocalLiveControlsReachPx.current else 0
    val captionPane = if (channel != null) LocalChannelCaptionPane.current else ChannelCaptionPane.Standard
    var surfaceRecoveryGeneration by remember { mutableIntStateOf(0) }
    val latestIsInPictureInPictureMode by rememberUpdatedState(isInPictureInPictureMode)
    val castManager: org.siloserver.silo.android.cast.SiloCastSessionManager = koinInject()
    val inRoom = !roomId.isNullOrBlank()
    // The activity's stop, not this destination's: closing the player stops
    // the destination too, and that exit sends the real plan summary itself.
    DisposableEffect(activity) {
        val activityLifecycle = (activity as? LifecycleOwner)?.lifecycle
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP && activity?.isChangingConfigurations != true) {
                viewModel.onAppLeftForeground(casting = !inRoom && castManager.castState.value.isConnected)
                if (!latestIsInPictureInPictureMode) {
                    val live = viewModel.uiState.value
                    live.sessionId?.let { sessionId ->
                        postResumeStallDetector.onSurfaceLost(
                            mountedPlaybackKey(sessionId, live.streamUrl, live.playbackPlan, live.mediaMountGeneration),
                        )
                    }
                }
            }
        }
        activityLifecycle?.addObserver(observer)
        onDispose { activityLifecycle?.removeObserver(observer) }
    }
    val backendFactory: VideoPlaybackBackendFactory = koinInject()
    val audioCapabilityManager: AudioCapabilityManager = koinInject()
    val capabilityDetector: PlaybackCapabilityDetector = koinInject()
    val subtitleManager: SubtitleManager = koinInject()
    // Bind the playback display before anything plans: the ViewModel's
    // initializer starts loading as soon as it exists, so the binding has to
    // happen during composition, not in a later effect.
    // The binding is owned: during a player-to-player transition the incoming
    // screen binds while the outgoing one is still composed, and the outgoing
    // screen's release only clears its own claim.
    // Keyed on the display id itself so an Activity that moves to another
    // display rebinds and the next plan describes the new panel. The
    // binding is a RememberObserver: Compose releases it when this player
    // leaves, when the key changes, and when a composition is abandoned
    // before it commits, and the owned release never clears a newer claim.
    val currentPlaybackDisplayId = context.playbackDisplayId()
    remember(currentPlaybackDisplayId, capabilityDetector) {
        capabilityDetector.bindPlaybackDisplay(currentPlaybackDisplayId)
    }
    // Re-probe whenever the output route generation moves, so track
    // selection sees the same display facts as capability detection.
    val outputRouteGeneration by audioCapabilityManager.outputRouteGeneration.collectAsState()
    val displayHdr = remember(outputRouteGeneration) {
        DisplayHdrProbe.probe(context, capabilityDetector.playbackDisplayId)
    }
    // Subtitle brightness checks the decoded range against the panel, with
    // the evidence tier kept so an unanswered probe is not read as SDR.
    LaunchedEffect(outputRouteGeneration, currentPlaybackDisplayId) {
        viewModel.subtitleBrightnessState.onDisplayHdrProbe(
            DisplayHdrProbe.probeDetailed(context, capabilityDetector.playbackDisplayId),
        )
    }
    val refreshRateMatcher = remember { RefreshRateMatcher() }
    val audioCaps by audioCapabilityManager.capabilities.collectAsState()
    var exitRequested by remember { mutableStateOf(false) }
    var dvSanitizerReported by remember { mutableStateOf(false) }
    var pictureInPictureVideoWidth by remember { mutableStateOf(16) }
    var pictureInPictureVideoHeight by remember { mutableStateOf(9) }
    // Display aspect of the decoded frame — coded size corrected for anamorphic
    // pixels, which is what AspectRatioFrameLayout actually fits. Deliberately 0
    // until the first video-size callback, so the letterbox probe measures
    // against the real frame rather than the 16:9 placeholder above.
    var codedVideoAspect by remember { mutableFloatStateOf(0f) }
    var pictureInPictureSourceRect by remember { mutableStateOf<Rect?>(null) }
    var nextUpVideoBounds by remember { mutableStateOf<Rect?>(null) }
    var playerRootBounds by remember { mutableStateOf<Rect?>(null) }
    val originalWindowBrightness = remember(activity) {
        activity?.window?.attributes?.screenBrightness
    }
    var playerBrightnessFraction by remember(activity, originalWindowBrightness) {
        mutableFloatStateOf(
            (
                originalWindowBrightness
                    ?.takeIf { it >= 0f }
                    ?: runCatching {
                        Settings.System.getInt(
                            context.contentResolver,
                            Settings.System.SCREEN_BRIGHTNESS,
                        ) / 255f
                    }.getOrDefault(0.5f)
                ).coerceIn(0f, 1f),
        )
    }

    DisposableEffect(activity, originalWindowBrightness) {
        onDispose {
            val window = activity?.window ?: return@onDispose
            val attributes = window.attributes
            attributes.screenBrightness = originalWindowBrightness ?: -1f
            window.attributes = attributes
        }
    }

    // Google Cast (Chromecast). Distinct from the NSD/mDNS SiloCast device
    // remote. When a Cast session connects, local Media3 is paused and a
    // "casting to <device>" overlay takes over; on disconnect, local playback
    // resumes at the remote position (Fix 6).
    val liveCastState by castManager.castState.collectAsState()
    // Cast stays out of a Watch Party (D7): no button, no pause or resume on
    // connect, no takeover overlay.
    // Nor on a Live TV channel, which plays on this device only.
    val castState = if (inRoom || channel != null) NoCastInWatchParty else liveCastState
    val castScope = rememberCoroutineScope()
    var wasCasting by remember { mutableStateOf(false) }
    var castHandOffs by remember { mutableIntStateOf(0) }
    val tabletopPaneLayout = remember(tabletopPosture, playerRootBounds, density.density) {
        val posture = tabletopPosture ?: return@remember null
        val rootBounds = playerRootBounds ?: return@remember null
        calculateTabletopPlayerPaneLayout(
            rootTopPx = rootBounds.top,
            rootBottomPx = rootBounds.bottom,
            foldTopPx = posture.foldBounds.top,
            foldBottomPx = posture.foldBounds.bottom,
            foldGuardPx = with(density) { 8.dp.roundToPx() },
        )
    }
    val useTabletopPlayerLayout =
        tabletopPaneLayout != null && !isInPictureInPictureMode && !castState.isConnected

    // Watch Party binding. Built once per roomId; null for solo playback. The
    // process-wide RoomSession owns the room socket; this screen owns only the
    // playback binding, and disposing it never leaves the party.
    val watchTogetherRepository: WatchTogetherRepository = koinInject()
    val roomSession: RoomSession = koinInject()
    val watchPartyAvailability: WatchPartyAvailabilityRepository = koinInject()
    val roomScope = rememberCoroutineScope()
    val watchParty = remember(roomId) {
        roomId?.takeIf { it.isNotBlank() }?.let { id ->
            WatchPartyPlayback(
                roomId = id,
                repository = watchTogetherRepository,
                roomSession = roomSession,
                availability = watchPartyAvailability,
                player = MobileRoomPlayerPort(viewModel),
                scope = roomScope,
            )
        }
    }
    fun subtitleTrackEntry(subtitles: List<PlayerSubtitleInfo>, selectedIndex: Int): VideoPlayerTrackEntry? {
        if (selectedIndex < 0) return null
        val subtitle = subtitles.getOrNull(selectedIndex) ?: return null
        return VideoPlayerTrackEntry(
            index = selectedIndex,
            label = subtitle.label ?: subtitle.language ?: "Subtitle ${selectedIndex + 1}",
            language = subtitle.language,
            isSelected = true,
            subtitle = subtitle,
        )
    }
    // This member's unanswered room seek: skips build on it and the timeline holds on it.
    val roomPendingSeekSeconds by remember(watchParty) {
        watchParty?.pendingSeekSeconds ?: MutableStateFlow<Double?>(null)
    }.collectAsState()
    DisposableEffect(watchParty) {
        watchParty?.start()
        onDispose {
            // Stops only this screen's binding. The application RoomSession
            // keeps the party until an explicit leave.
            watchParty?.dispose()
        }
    }
    val roomSnapshot by watchParty?.room.collectOrDefault(null)
    val roomCatchingUp by watchParty?.catchingUp.collectOrDefault(false)
    val roomOfferLowerQuality by watchParty?.offerLowerQuality.collectOrDefault(false)
    val roomSuspended by viewModel.roomSuspended.collectAsState()
    // The room's countdown can cover this same item without a local Next Up.
    // The controller listener can also outlive the item it started with.
    var touchesLocked by remember(
        uiState.contentId, uiState.showUpNext, uiState.error, castState.isConnected, roomSnapshot?.upNext != null,
    ) { mutableStateOf(false) }
    val clearTouchLock by rememberUpdatedState { touchesLocked = false }
    if (touchesLocked) {
        DisposableEffect(viewModel) {
            viewModel.onTouchLockChanged(true)
            onDispose { viewModel.onTouchLockChanged(false) }
        }
    }

    // Leaves the player the way Back does. Runs once.
    fun exitPlayer() {
        if (exitRequested) return
        exitRequested = true
        viewModel.onExit()
        onClose()
    }

    val devices: RemoteDevices = koinInject()
    val inGroup = devices.isPlayingInGroup(uiState.sessionId)
    var fastForwardHoldActive by remember(inGroup, uiState.sessionId) { mutableStateOf(false) }
    val windowInfo = LocalWindowInfo.current
    val remoteEngine = remember(viewModel) {
        RemoteEngine(
            paused = { viewModel.uiState.value.isPaused },
            grouped = { devices.state.value.isGroupedOn(viewModel.uiState.value.contentId) },
            watched = { windowInfo.isWindowFocused },
            sourcePosition = viewModel::groupSourcePosition,
        )
    }
    val remoteOwner = remember(viewModel) {
        RemotePlayer(
            position = remoteEngine::position,
            ready = remoteEngine::ready,
            ended = remoteEngine::ended,
            interrupted = remoteEngine::interrupted,
            visible = { (activity as? LifecycleOwner)?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.STARTED) != false },
            start = remoteEngine::start,
            regain = remoteEngine::regain,
            hold = remoteEngine::hold,
            speeds = viewModel::setRoomCorrectionRate,
            speed = remoteEngine::speed,
            play = { playing, byViewer ->
                viewModel.applyGroupPlaying(playing, byViewer)
                if (!playing) remoteEngine.pause()
            },
            seek = viewModel::applyGroupSeek,
            exit = { viewModel.remoteStop() },
            unsettledSeek = { viewModel.unsettledSeekTarget },
            seeking = { viewModel.isSeekPending },
            autoAdvances = { viewModel.autoAdvances },
            asksIfWatching = { viewModel.asksIfWatching },
            audio = { viewModel.audioOutput.value },
        )
    }
    RemotePlayerBinding(devices, viewModel.uiState, remoteOwner) { sample ->
        val version = sample.versions.getOrNull(sample.selectedVersionIndex)
        RemoteOutput(
            sample.contentId, sample.mediaFileId, sample.sessionId, sample.position, sample.duration, sample.isPaused,
            selectedServerAudioTrackIndex(sample.selectedAudioIndex, version?.audioTracks.orEmpty()),
            selectedServerSubtitleTrackIndex(sample.selectedSubtitleIndex, sample.subtitleTracks),
            !sample.isLoading && !sample.awaitingFirstFrame, sample.error != null, remotePlayback?.attempt,
            eligible = !inRoom && channel == null && !castState.isConnected && shuffleId == null,
            buffering = sample.isBuffering,
            advancing = sample.isNextUpTransitioning && sample.error == null,
        )
    }

    // Replaces the player with the Watch Party hub: after process death (the
    // room token was memory-only, so nothing is re-adopted; the hub offers
    // Rejoin) and when the party ended (the hub explains why).
    fun replacePlayerWithHub() {
        if (exitRequested) return
        exitRequested = true
        viewModel.onExit()
        onOpenPartyHub()
    }

    // Every play/pause input in a party. While playback is held locally
    // (audio focus, sleep timer, background) and the room plays, Play resumes
    // this device alone and the binding re-syncs it; no room request is sent.
    fun requestRoomPlayPause(party: WatchPartyPlayback, pause: Boolean) {
        if (!pause && viewModel.roomSuspended.value) {
            val snapshot = party.room.value
            val roomPlaying = snapshot != null &&
                !snapshot.isPaused &&
                snapshot.playbackState == RoomPlaybackState.Playing
            viewModel.endRoomSuspensions(resumeLocally = roomPlaying)
            if (snapshot == null || !snapshot.isPaused) return
        }
        party.requestPlayPause(pause)
    }

    // The room, not the route, decides what plays: each new playback epoch
    // (Start, Select, Promote, source fallback) loads the room's exact file,
    // paused at the room position.
    LaunchedEffect(watchParty) {
        val party = watchParty ?: return@LaunchedEffect
        party.playbackContext.collect { playback ->
            if (playback != null && !exitRequested) viewModel.startRoomPlayback(playback)
        }
    }

    // Host Stop returns everyone to the retained lobby. An engagement that
    // ends or moves elsewhere (another room, sign-out) closes the player.
    LaunchedEffect(watchParty) {
        val party = watchParty ?: return@LaunchedEffect
        val id = roomId ?: return@LaunchedEffect
        // A restored party route with no live membership (process death):
        // open the hub, which offers Rejoin, instead of re-adopting silently.
        if (party.room.value == null && party.ended.value == null) {
            replacePlayerWithHub()
            return@LaunchedEffect
        }
        val present = withTimeoutOrNull(ROOM_PRESENCE_TIMEOUT_MS) {
            party.room.first { it?.roomId == id }
        }
        if (present == null) {
            if (!exitRequested && party.ended.value == null) {
                Toast.makeText(context, strings.getString(CommonR.string.player_watchParty_unavailable), Toast.LENGTH_SHORT).show()
                exitPlayer()
            }
            return@LaunchedEffect
        }
        party.room.collect { snapshot ->
            if (exitRequested) return@collect
            when {
                // An ended party is explained by the effect below.
                snapshot == null || snapshot.roomId != id -> if (party.ended.value == null) exitPlayer()
                snapshot.confirmedLobby -> {
                    if (snapshot.selfRole != MemberRole.Host) {
                        Toast.makeText(context, strings.getString(CommonR.string.player_watchParty_hostStoppedPlayback), Toast.LENGTH_SHORT).show()
                    }
                    exitRequested = true
                    viewModel.onExit()
                    onOpenPartyLobby(id)
                }
            }
        }
    }

    // The party ended (the host ended it or left, or this profile joined on
    // another device): leave the player for the hub, which says why and
    // offers Rejoin when the party itself goes on.
    LaunchedEffect(watchParty) {
        val party = watchParty ?: return@LaunchedEffect
        party.ended.filterNotNull().first()
        replacePlayerWithHub()
    }

    // In-playback status the room implies: who it waits for, whether this
    // viewer is catching up, whether the host is away, and a reconnect that
    // has lasted two seconds. Events that happen once (the party kept
    // playing, it went on without someone) show briefly above it.
    val roomConnection by watchTogetherRepository.connectionState.collectAsState()
    val showRoomReconnect = rememberWatchPartyReconnectNotice(
        disconnected = inRoom && roomSnapshot != null && !roomConnection.writable,
        since = roomConnection.disconnectedAtMs,
    )
    val roomStatus: String? = roomSnapshot?.let { room ->
        val waitingFor = watchPartyWaitingNames(room)
        when {
            showRoomReconnect -> if (!roomConnection.everConnected) {
                stringResource(CommonR.string.player_watchParty_connecting)
            } else {
                stringResource(CommonR.string.watchParty_player_reconnecting)
            }
            !room.hostConnected && room.selfRole != MemberRole.Host ->
                stringResource(CommonR.string.player_watchParty_hostLostConnection)
            roomCatchingUp -> stringResource(CommonR.string.player_watchParty_catchingUp)
            room.playbackState == RoomPlaybackState.Waiting -> if (waitingFor.isEmpty()) {
                stringResource(CommonR.string.player_watchParty_syncing)
            } else {
                stringResourceWithNames(
                    CommonR.string.player_watchParty_syncingWaitingFor,
                    formatWatchPartyNames(waitingFor),
                )
            }
            else -> null
        }
    }
    var roomEventNotice by remember { mutableStateOf<Pair<Long, String>?>(null) }
    LaunchedEffect(watchParty) {
        val party = watchParty ?: return@LaunchedEffect
        var previous = party.room.value
        party.room.collect { next ->
            val leftBehind = watchPartyLeftBehindNames(previous, next)
            if (leftBehind.isNotEmpty()) {
                roomEventNotice = SystemClock.elapsedRealtime() to
                    strings.getString(CommonR.string.player_watchParty_continuingWithout, formatWatchPartyNames(leftBehind))
            }
            previous = next
        }
    }
    LaunchedEffect(watchParty) {
        val party = watchParty ?: return@LaunchedEffect
        var wasCatchingUp = party.catchingUp.value
        party.catchingUp.collect { catchingUp ->
            if (catchingUp && !wasCatchingUp) {
                roomEventNotice = SystemClock.elapsedRealtime() to
                    strings.getString(CommonR.string.player_watchParty_keptPlaying)
            }
            wasCatchingUp = catchingUp
        }
    }
    LaunchedEffect(roomEventNotice?.first) {
        val shown = roomEventNotice ?: return@LaunchedEffect
        delay(ROOM_EVENT_NOTICE_MS)
        if (roomEventNotice?.first == shown.first) roomEventNotice = null
    }

    // Solo video has its own window with no page of the app behind it, so Back
    // closes that window. Menus and prompts register later and take Back first.
    // A channel leaves Back to its viewer, which docks it.
    BackHandler(enabled = !inRoom && channel == null) { exitPlayer() }

    // Back in a party opens the party panel over the retained player; the
    // panel's own actions decide whether the player goes away.
    var partyPanelVisible by rememberSaveable { mutableStateOf(false) }
    BackHandler(enabled = inRoom && !partyPanelVisible && !touchesLocked) { partyPanelVisible = true }

    // Denied, reconnecting, and undelivered inputs each show, repeats included.
    LaunchedEffect(watchParty) {
        val party = watchParty ?: return@LaunchedEffect
        party.notices.collect { notice ->
            Toast.makeText(context, context.localizedWatchPartyNotice(notice), Toast.LENGTH_SHORT).show()
        }
    }

    // A server refusal of the room's file goes to the room, which may move
    // everyone to another source; the context then changes and playback
    // reloads. Otherwise the error stays: this device never picks a file.
    LaunchedEffect(watchParty) {
        val party = watchParty ?: return@LaunchedEffect
        viewModel.roomRefusal.filterNotNull().collect { refusal ->
            viewModel.consumeRoomRefusal(refusal)
            party.reportRefusal(refusal.context, refusal.fileId, refusal.reason)
        }
    }

    // A quality change restarts the binding's reload pacing and its offer.
    LaunchedEffect(watchParty) {
        val party = watchParty ?: return@LaunchedEffect
        viewModel.roomQualityChanges.collect { party.binding.onQualityChanged() }
    }
    // An in-place audio track switch may change the output path: rate support is measured again.
    LaunchedEffect(watchParty) {
        val party = watchParty ?: return@LaunchedEffect
        viewModel.roomAudioTrackChanges.collect { party.binding.onAudioTrackChanged() }
    }

    // Per-session playback control socket (admin remote control). Bound for the
    // lifetime of a sessionId; the loop reconnects on its own and never
    // interrupts playback. Separate from the Watch Party socket.
    val playbackRealtimeClient: org.siloserver.silo.network.PlaybackRealtimeClient = koinInject()
    LaunchedEffect(uiState.sessionId) {
        val id = uiState.sessionId ?: return@LaunchedEffect
        PlaybackRealtimeController(
            sessionId = id,
            client = playbackRealtimeClient,
            viewModel = viewModel,
            scope = this, // cancelled when sessionId changes / screen leaves
            // In a party, remote transport asks the room like any other input.
            roomTransport = watchParty?.let { party ->
                { action -> routeRemoteTransportToRoom(action, party, viewModel.uiState.value.isPaused) }
            },
        ).start()
    }
    // Mark party membership for the ViewModel's gates before the room's
    // playback context arrives.
    LaunchedEffect(roomId) {
        viewModel.setInWatchTogetherRoom(inRoom)
    }
    // A remote "stop"/"terminate" command tears the screen down like a back
    // press. In a party it ends only this device's engagement; the room goes
    // on (a host's leave starts the two-minute grace). An administrator's stop,
    // or the server's end of a session paused too long, also says why, once: a 410 for the same stop arriving after the command
    // finds the exit already under way. The screen's context keeps the toast
    // on the display the player is on; text toasts outlive the activity.
    LaunchedEffect(Unit) {
        viewModel.remoteStopRequests.collect { notice ->
            if (notice != null && !exitRequested) {
                Toast.makeText(context, notice.text(context), Toast.LENGTH_LONG).show()
            }
            watchParty?.leave()
            exitPlayer()
        }
    }

    // Surface transient Watch Party server rejections as a brief Toast. These
    // flow on the repository's errors stream and never eject the user. Only
    // collected while bound to a room.
    LaunchedEffect(watchParty) {
        if (watchParty != null) {
            watchTogetherRepository.errors.collect { message ->
                if (message.isNotBlank()) {
                    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    // MediaController connection is async — it returns a ListenableFuture that
    // resolves when the service binds. We hold the controller in a compose
    // state so downstream effects can re-run once it's ready.
    var mediaController by remember { mutableStateOf<MediaController?>(null) }
    val playWhenReadyReconciliationGate = remember(mediaController, roomId) {
        PlayWhenReadyReconciliationGate()
    }
    // Seeks this screen sends to Media3, so a party can tell a notification,
    // headset, or Assistant seek from its own.
    val issuedSeeks = remember { IssuedSeekTracker() }
    // The player's own clock. The MediaController reports the title's time,
    // which a stream that starts part way through runs behind.
    val streamPlayer: () -> Player? = { activePlayerHolder.player.value }
    val sampleRoomEngine: (Player) -> Unit = { player ->
        val offsetMs = player.currentMediaItem?.timelineOffsetMs ?: 0L
        viewModel.onRoomEngineSample(
            positionMs = player.currentPosition - offsetMs,
            bufferedPositionMs = player.bufferedPosition - offsetMs,
            playWhenReady = player.playWhenReady,
            isPlaying = player.isPlaying,
            playbackState = player.playbackState,
            currentItemSeekable = player.isCurrentMediaItemSeekable,
            playbackSpeed = player.playbackParameters.speed.toDouble(),
        )
    }
    // service. The video PlayerView binds its SurfaceView directly to this (NOT the
    // MediaController) so the engine receives proper surface-lifecycle callbacks
    // (surfaceCreated/Changed/Destroyed) and recovers across seek/recreate/rotation
    // underlying player). Re-binds automatically when the engine swaps.
    val sessionPlayer by activePlayerHolder.player.collectAsState()
    val backendPlayer = sessionPlayer
    remoteEngine.Bind(sessionPlayer, playWhenReadyReconciliationGate)
    val videoBackend = remember(backendPlayer, backendFactory) {
        backendPlayer?.let { player ->
            backendFactory.create(
                player = player,
            )
        }
    }
    // A neutral-v3 replan publishes replacement route state before the
    // corresponding Compose mount effect runs. Subtitle restoration must wait
    // for that exact media generation rather than racing a newly mounted route.
    val mountedSubtitleMount by viewModel.mountedSubtitleMount.collectAsState()
    // False until presets have been applied once for the current backend, so
    // only later capability changes wait for the route to settle.
    var trackPresetsApplied by remember(videoBackend) { mutableStateOf(false) }

    // Applies a local audio switch. The ViewModel does not commit on this call:
    // AudioTrackManager returns Unit and does nothing silently when the group is
    // absent, so it waits for a snapshot showing the target selected.
    LaunchedEffect(videoBackend) {
        val backend = videoBackend ?: return@LaunchedEffect
        viewModel.pendingLocalAudioSelection.collect { request ->
            request ?: return@collect
            backend.selectAudioTrack(
                VideoPlayerTrackEntry(
                    index = request.targetOrdinal,
                    label = "",
                    language = null,
                    isSelected = true,
                ),
            )
        }
    }

    LaunchedEffect(videoBackend) {
        videoBackend?.let { backend ->
            viewModel.onBackendCapabilities(backend.capabilities)
        }
    }
    // The stats' Connection path row follows each mount and the Local route.
    LaunchedEffect(videoBackend) {
        videoBackend?.connectionPath?.collect(viewModel::onConnectionPath)
    }

    val latestVideoBackend by rememberUpdatedState(videoBackend)
    // The player only while it holds what this screen mounted. Every screen
    // shares it, so another one (a play link opened beside this) can have put
    // its own title there, and swiping the app away empties it.
    val ownStream: () -> Player? = {
        streamPlayer()?.takeIf {
            it.holdsOwnStream(latestVideoBackend?.activeMountInstanceId, viewModel.uiState.value.contentId)
        }
    }
    val samplePosition: () -> Unit = {
        ownStream()?.let { stream ->
            viewModel.onPositionChanged(
                stream.currentPosition,
                stream.duration,
                stream.bufferedPosition.coerceAtLeast(0L),
                renderedFrames = stream.renderedVideoFrames(),
            )
        }
    }
    DisposableEffect(context) {
        val sessionToken = SessionToken(
            context,
            ComponentName(context, SiloPlaybackService::class.java),
        )
        val future = MediaController.Builder(context, sessionToken).buildAsync()
        future.addListener(
            {
                if (future.isDone && !future.isCancelled) {
                    mediaController = runCatching { future.get() }.getOrNull()
                }
            },
            MoreExecutors.directExecutor(),
        )
        onDispose {
            val shouldClearPlayback = shouldClearPlaybackOnControllerDispose(
                isChangingConfigurations = activity?.isChangingConfigurations == true,
            )
            // A configuration recreation releases only this controller connection;
            // the retained ViewModel and service player keep the active session.
            // A real destination exit still clears Media3 before releasing,
            // unless a player screen that replaced this one has already mounted
            // its stream.
            if (shouldClearPlayback) {
                stopSessionPlayerOnScreenExit(
                    player = activePlayerHolder.player.value,
                    ownMountInstanceId = latestVideoBackend?.activeMountInstanceId,
                )
            }
            mediaController?.release()
            mediaController = null
            if (!future.isDone) future.cancel(true)
        }
    }

    // A failed skip or reload leaves the last stream on the player, sound and
    // all. Collected, because composition stops while the phone is locked.
    LaunchedEffect(sessionPlayer, videoBackend) {
        viewModel.uiState.map { it.error != null }.distinctUntilChanged().collect { failed ->
            if (failed) clearFailedSessionStream(sessionPlayer, videoBackend?.activeMountInstanceId)
        }
    }

    // Next episode is Off. In the background the position stops updating and
    // composition stops, so report the end and clear the player here.
    LaunchedEffect(Unit) {
        viewModel.closeOnPlaybackEnd.collect {
            if (exitRequested) return@collect
            samplePosition()
            exitPlayer()
            stopSessionPlayerOnScreenExit(activePlayerHolder.player.value, latestVideoBackend?.activeMountInstanceId)
        }
    }

    // The finished item behind a failed Up Next stops here too while the phone is locked.
    LaunchedEffect(mediaController, playWhenReadyReconciliationGate) {
        val controller = mediaController ?: return@LaunchedEffect
        viewModel.uiState.map { it.finishedBehindUpNext }.distinctUntilChanged().collect { finished ->
            if (finished && controller.playWhenReady && playWhenReadyReconciliationGate.requestProgrammaticChange(false)) {
                controller.playWhenReady = false
            }
        }
    }

    // While a cast session is live, opening ANY item routes it to the receiver:
    // once the local player knows its file id, stage a cast session for it
    // (idempotent — castState.fileId flips to the staged file, ending the loop).
    LaunchedEffect(castState.isConnected, castState.fileId, uiState.mediaFileId) {
        val fileId = uiState.mediaFileId
        if (castState.isConnected && fileId != null && !castState.hasFile(fileId)) {
            // prepareGoogleCastMedia is single-flight, so this may resolve to
            // the same spec the cast-button path is already staging — recheck
            // the LIVE cast state before loading to avoid a duplicate load.
            val spec = viewModel.prepareGoogleCastMedia()
            if (spec != null && !castManager.castState.value.hasFile(spec.fileId)) {
                castManager.prepareMedia(spec)
            }
        }
    }

    // The receiver plays the title now, so this phone's own session for it ends.
    // Collected, because composition stops while the phone is locked.
    LaunchedEffect(sessionPlayer, videoBackend, inRoom) {
        if (inRoom) return@LaunchedEffect
        combine(castManager.castState, viewModel.uiState) { cast, state ->
            state.mediaFileId?.takeIf {
                cast.isConnected && cast.isLoaded && cast.hasFile(it) && viewModel.canHandOffToCast(state, it)
            }
        }.distinctUntilChanged().collect { fileId ->
            if (fileId != null && viewModel.handOffToCast(fileId)) {
                castHandOffs++
                clearFailedSessionStream(sessionPlayer, videoBackend?.activeMountInstanceId)
            }
        }
    }

    // Cast connect/disconnect → pause/resume local Media3. On connect, pause
    // locally (the dongle is now the surface). On disconnect, resume where the
    // remote left off (Fix 6: getLastPosition), in a new session when the
    // receiver's load ended the one here. Also after a handoff: a cast can start
    // and end between two frames, and composition then never saw it.
    LaunchedEffect(castState.isConnected, castHandOffs) {
        viewModel.castOwnsPlayback = castState.isConnected
        if (castState.isConnected && !wasCasting) {
            wasCasting = true
            viewModel.remotePause()
            mediaController?.let { controller ->
                if (controller.playWhenReady) {
                    if (playWhenReadyReconciliationGate.requestProgrammaticChange(false)) {
                        controller.pause()
                    }
                } else {
                    controller.pause()
                }
            }
        } else if (!castState.isConnected && viewModel.resumeAfterCast(castManager.getLastPosition())) {
            wasCasting = false
        } else if (!castState.isConnected && wasCasting) {
            wasCasting = false
            val resumeAt = castManager.getLastPosition()
            if (resumeAt > 0.0) viewModel.remoteSeek(resumeAt)
            viewModel.remoteUnpause()
            // Still paused: Up Next stands over a finished item.
            mediaController?.takeUnless { viewModel.uiState.value.isPaused }?.let { controller ->
                if (!controller.playWhenReady) {
                    if (playWhenReadyReconciliationGate.requestProgrammaticChange(true)) {
                        controller.play()
                    }
                } else {
                    controller.play()
                }
            }
        }
    }

    val hdrEnabled by viewModel.hdrEnabled.collectAsState()
    val preferredPlaybackSpeed by viewModel.playbackSpeed.collectAsState()
    // A speed other than 1x plays only on decoded audio (see
    // PlaybackSpeedAudioPolicy). Groups, parties and channels ignore the saved speed.
    val decodedAudioForSpeed = !inRoom && !inGroup && channel == null &&
        PlaybackSpeedAudioPolicy.needsDecodedAudio(preferredPlaybackSpeed)
    var presetsDecodedAudioForSpeed by remember(videoBackend) { mutableStateOf(false) }
    val presetsSettle = remember(videoBackend) { TrackSelectionSettle(TrackSelectionSettleMs) }

    // Apply capability-aware track selection presets. Re-runs on capability
    // or profile-language change so a mid-session HDMI hot-plug / Bluetooth
    // pair rebuilds the preferred-MIME ordering. When the user has disabled
    // HDR via the playback settings sheet, we hand the presets builder an
    // empty HdrCapabilities so the track selector stops preferring HDR
    // tracks (and the refresh-rate matcher's HDR branches stay quiet).
    LaunchedEffect(
        mediaController,
        videoBackend,
        audioCaps,
        uiState.preferredAudioLanguage,
        uiState.preferredTextLanguage,
        hdrEnabled,
        decodedAudioForSpeed,
    ) {
        val backend = videoBackend ?: return@LaunchedEffect
        // Let the audio route settle first — see the TV screen's copy of this.
        // Here the route change is a headphone unplug or a Bluetooth drop
        // rather than an HDMI switch, but the failure is the same: a
        // reselection during a sink rebuild has no media period to seek.
        // A speed change moves no route, so it applies at once unless a
        // settle is already under way.
        delay(
            presetsSettle.waitMs(
                routeInputs = listOf(
                    mediaController,
                    audioCaps,
                    uiState.preferredAudioLanguage,
                    uiState.preferredTextLanguage,
                    hdrEnabled,
                ),
                applied = trackPresetsApplied,
            ),
        )
        // Only a REAL application counts — see the TV screen's copy.
        if (backend.applyTrackSelection(
                audioCaps = audioCaps,
                displayHdr = if (hdrEnabled) displayHdr else org.siloserver.silo.model.playback.HdrCapabilities(),
                preferredAudioLanguage = uiState.preferredAudioLanguage,
                preferredTextLanguage = uiState.preferredTextLanguage,
                hdrEnabled = hdrEnabled,
                decodedAudioForSpeed = decodedAudioForSpeed,
            )
        ) {
            trackPresetsApplied = true
            presetsDecodedAudioForSpeed = decodedAudioForSpeed
        }
    }
    // A download has no planned route to reopen; it decodes from its next start.
    DecodedAudioRemountEffect(
        backend = videoBackend,
        presetsApplied = decodedAudioForSpeed && presetsDecodedAudioForSpeed && uiState.playbackPlan != null,
        audioOutput = viewModel.audioOutput,
        remount = viewModel::remountForDecodedAudio,
    )

    // Mirror the user's preferred playback speed onto the live MediaController,
    // with hold-to-2x as a transient override that never writes the setting.
    // Re-runs whenever the controller binds, the setting changes, or the user
    // presses/releases the phone player's fast-forward hold gesture.
    // A party plays at 1x apart from the binding's temporary catch-up rate: the
    // saved speed and hold-to-2x do not apply, and nothing is saved.
    // Also re-runs when a new AudioTrack starts: Media3 replaces a speed the
    // old audio path could not play with 1x, and keeps 1x on the new one.
    val roomCorrectionRate by viewModel.roomCorrectionRate.collectAsState()
    val audioOutput by viewModel.audioOutput.collectAsState()
    LaunchedEffect(
        mediaController,
        preferredPlaybackSpeed,
        fastForwardHoldActive,
        inRoom,
        inGroup,
        roomCorrectionRate,
        audioOutput,
    ) {
        val controller = mediaController ?: return@LaunchedEffect
        if (inRoom || inGroup) {
            controller.setPlaybackSpeed((roomCorrectionRate ?: 1.0).toFloat())
        } else if (channel != null) {
            // A channel plays at 1x: anything faster would pass the channel's position.
            controller.setPlaybackSpeed(1.0f)
        } else if (fastForwardHoldActive) {
            controller.setPlaybackSpeed(2.0f)
        } else {
            controller.setPlaybackSpeed(preferredPlaybackSpeed.toFloat())
        }
    }

    // Load content on first composition
    LaunchedEffect(
        contentId,
        initialFileId,
        initialVersionChosen,
        initialQuality,
        initialAudioTrackIndex,
        initialSubtitleTrackIndex,
        resumePositionOverride,
    ) {
        // A party starts from the room's playback context (above), never from
        // the route, so nothing plays solo first.
        if (inRoom) return@LaunchedEffect
        if (!viewModel.claimInitialRouteLoad()) return@LaunchedEffect
        viewModel.attachShuffle(shuffleId)
        source?.let { viewModel.choosePlaySource(it, contentId, initialFileId) }
        remotePlayback?.let { viewModel.continueUnattended(it.autoAdvances) }
        viewModel.loadContent(
            libraryId = libraryId,
            contentId = contentId,
            preferredFileId = initialFileId,
            preferredQuality = initialQuality,
            initialAudioTrackIndex = initialAudioTrackIndex,
            initialSubtitleTrackIndex = initialSubtitleTrackIndex,
            resumePositionOverride = resumePositionOverride,
            routeResumePositionSeconds = resumePositionOverride,
            versionChosen = initialVersionChosen,
            suppressResumeRewind = channel != null || remotePlayback != null,
            channel = channel?.context,
            remoteAttempt = remotePlayback?.attempt,
            subtitlePicked = remotePlayback?.subtitlePicked != false,
            preservePaused = remotePlayback?.paused,
            playIntent = true,
        )
    }

    if (channel != null) {
        val latestChannel by rememberUpdatedState(channel)
        LaunchedEffect(viewModel) { viewModel.channelEnded.collect { latestChannel.onEnded() } }
        // A stream that ended short of its file is a play that failed.
        LaunchedEffect(viewModel) { viewModel.channelBroke.collect { latestChannel.onStartFailed(true, null, false) } }
        // A start that failed, or a play that broke and could not recover:
        // the channel screen takes over and tries again by its own rules.
        val reason = uiState.error?.text()
        LaunchedEffect(uiState.error != null && !uiState.isLoading) {
            if (uiState.error != null && !uiState.isLoading) latestChannel.onStartFailed(
                viewModel.channelFailureTransient, reason, viewModel.channelHasNoStream,
            )
        }
        LaunchedEffect(viewModel) {
            viewModel.playbackClock.collect { clock ->
                val state = viewModel.uiState.value
                if (!state.awaitingFirstFrame) latestChannel.onPlayback(clock.position, state.isPlaying && !state.isPaused)
            }
        }
        DisposableEffect(viewModel) {
            latestChannel.onTransport(viewModel::goToLive)
            onDispose { latestChannel.onTransport(null) }
        }
    }

    // Immersive mode: hide system bars
    DisposableEffect(activity) {
        if (activity != null && channel == null) {
            val window = activity.window
            val insetsController = WindowCompat.getInsetsController(window, window.decorView)
            insetsController.hide(WindowInsetsCompat.Type.systemBars())
            insetsController.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE

            refreshRateMatcher.attach(activity)

            onDispose {
                refreshRateMatcher.restore()
                insetsController.show(WindowInsetsCompat.Type.systemBars())
                // Explicitly UNSPECIFIED, never a captured "original": with
                // stacked player entries (e.g. opening items while casting) the
                // capture could be the landscape lock a previous player set,
                // leaving the app stuck horizontal after exit.
                activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
        } else {
            onDispose { }
        }
    }

    // Keep the screen awake only while video is actively playing. ExoPlayer —
    // unlike iOS AVPlayer (preventsDisplaySleepDuringVideoPlayback) — does not
    // manage the display, so without this the system sleep timer dims/locks the
    // screen mid-playback. Held during play and buffering, released the moment
    // playback pauses and when leaving the player, so it never keeps the screen
    // on during paused video or menus (user report: Pixel 8 Pro / S25 Ultra).
    val keepScreenAwake = !uiState.isPaused && (uiState.isPlaying || uiState.isBuffering)
    DisposableEffect(activity, keepScreenAwake) {
        val window = activity?.window
        if (keepScreenAwake) {
            window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose { window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }

    // Wait for the saved mode before requesting orientation. Android 16
    // large screens, tabletop posture and casting own their own geometry.
    val configuration = LocalConfiguration.current
    val landscape = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    val canRotate = supportsPlayerOrientationLock(
        sdkInt = Build.VERSION.SDK_INT,
        smallestScreenWidthDp = configuration.smallestScreenWidthDp,
    ) && !castState.isConnected && tabletopPosture == null
    val savedLock by viewModel.orientationLockedResolved.collectAsState()
    var sessionRotation by remember { mutableStateOf<PlayerRotation?>(null) }
    val rotation = sessionRotation ?: savedLock?.let(PlayerRotation::fromPreference)
    // Request nothing while small. If Android has to turn the window as it leaves Picture in Picture, it
    // can lose the window's surface: a black player that ignores touch. The player resumes once it has left.
    LaunchedEffect(activity, rotation, canRotate, isInPictureInPictureMode) {
        // The channel screen turns the phone itself.
        if (channel != null) return@LaunchedEffect
        if (!canRotate || isInPictureInPictureMode) {
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        } else if (rotation != null) {
            lifecycleOwner.lifecycle.withResumed { activity?.requestedOrientation = rotation.request }
        }
    }
    if (channel == null && canRotate && rotation != null) {
        FollowManualRotation(rotation, landscape) { sessionRotation = null }
    }

    // Set up the media item when its stream is ready, on screen or not.
    LaunchedEffect(videoBackend, lifecycleOwner, inRoom) {
        val backend = videoBackend ?: return@LaunchedEffect
        mountStreams(viewModel.presentationState, lifecycleOwner.lifecycle, waitForScreen = inRoom) { state ->
            if (exitRequested) return@mountStreams
            val streamUrl = state.streamUrl ?: return@mountStreams
            val playMethod = state.playMethod ?: return@mountStreams
            if (!viewModel.shouldApplyMediaMount(state.mediaMountGeneration)) return@mountStreams
            val serverUrl = state.serverUrl
            // serverUrl is intentionally empty for local-file playback (offline
            // path sets streamUrl to a local file/content URI and serverUrl=""). For remote playback
            // we still need to wait for the server session to resolve.
            val isLocalMedia = streamUrl.startsWith("file://") || streamUrl.startsWith("content://")
            if (!isLocalMedia && serverUrl.isEmpty()) return@mountStreams

            // Transport selection belongs to PlayerViewModel. In particular, never
            // replace an online V3 stream with a downloaded URI here: doing so would
            // mount local bytes while the ViewModel continued to map seeks through
            // the server plan's source/player timeline. The offline-first path
            // already publishes its local URI with no session or playback plan.
            val effectiveStreamUrl = streamUrl
            val plan = state.playbackPlan
            val delivery = plan?.delivery ?: state.delivery

            val mediaSpec = VideoPlayerMediaSpec(
                contentId = state.contentId,
                mountToken = state.mediaMountGeneration,
                streamUrl = effectiveStreamUrl,
                // Local files play as progressive (DIRECT), regardless of how
                // the server originally provisioned the session.
                playMethod = playMethod,
                delivery = delivery,
                serverUrl = serverUrl,
                container = state.container,
                subtitles = subtitlesForVideoMediaMount(
                    subtitles = state.subtitleTracks,
                    playbackPlan = plan,
                    subtitleIdentity = state.localSubtitleMountIdentity
                        ?: state.committedSubtitleIdentity,
                ),
                title = state.title.ifBlank { null },
                subtitle = state.displaySubtitle(context).ifBlank { null },
                artworkUrl = state.artworkUrl,
                startPositionSeconds = state.startPosition,
                timelineOffsetSeconds = plan?.timeline?.timelineOffsetSeconds ?: 0.0,
                durationSeconds = viewModel.uiState.value.duration,
                audioPassthroughCodecs = plan.validatedPassthroughCodecs(),
                requestHeaders = state.requestHeaders,
                authorizedMediaOriginSessionId = state.authorizedMediaOriginSessionId,
                expectedDynamicRange = plan?.source?.hdrFormat,
                expectedColorRange = plan.validatedColorRangeFallback(),
                transformations = plan?.executableMedia3ClientTransformations().orEmpty(),
                runtimeCorrections = plan?.runtimeCorrections.orEmpty(),
                activeClaims = plan?.activeOriginalHttpClaims().orEmpty(),
                // Watch Party playback stays on the saved address, but on a Direct-only device.
                allowsLocalRoute = streamMayTakeLocalRoute(inWatchParty = inRoom, plan),
                plannedBitrateBps = if (!isLocalMedia) plannedProgressiveBitrateBps(plan, delivery) else null,
            )
            if (!isLocalMedia && state.sessionId != null) {
                PlaybackRuntimeCorrectionMetrics.reset()
                dvSanitizerReported = false
                startupStallDetector.onMounted(
                    sessionKey = mountedPlaybackKey(state.sessionId, effectiveStreamUrl, plan, state.mediaMountGeneration),
                    playMethod = playMethod,
                    startPositionMs = mediaSpec.startPositionMs,
                    nowMs = SystemClock.elapsedRealtime(),
                    clientTransformations = mediaSpec.transformations,
                )
                postResumeStallDetector.onMounted(
                    mountedPlaybackKey(state.sessionId, effectiveStreamUrl, plan, state.mediaMountGeneration),
                )
            }
            // The surface keeps the previous stream's frame until the new one decodes
            // its own, and its geometry describes that stale frame. Forgetting it
            // gates the letterbox probe off until Media3 reports a video size again,
            // so the outgoing episode's matte can never settle, or be cached, under
            // the incoming one's key. The PiP dimensions above are deliberately kept:
            // they size a window that must not collapse mid-transition.
            codedVideoAspect = 0f
            viewModel.onSubtitleMediaMountChanging()
            backend.mount(mediaSpec, playWhenReady = remoteEngine.plays())
            viewModel.onSubtitleMediaMountApplied(MobileSubtitleMount(state.mediaMountGeneration, state.subtitleRefreshNonce))
            viewModel.onSubtitleCuesMounted(state.subtitleCueRevisions)
            viewModel.onMediaMountApplied(state.mediaMountGeneration)
        }
    }

    // Mid-playback subtitle refresh (downloaded / AI-generated tracks).
    // Subtitle configs are baked into the MediaItem at build time, so when
    // refreshSubtitles merges new tracks it bumps subtitleRefreshNonce and we
    // ask the shared mounter to refresh the SAME stream's MediaItem with the
    // enlarged subtitle list while preserving position/playWhenReady.
    // The session is NOT restarted (web parity).
    LaunchedEffect(videoBackend, uiState.subtitleRefreshNonce) {
        if (exitRequested) return@LaunchedEffect
        if (uiState.subtitleRefreshNonce == 0) return@LaunchedEffect
        val backend = videoBackend ?: return@LaunchedEffect
        if (!viewModel.claimSubtitleRefresh(uiState.subtitleRefreshNonce)) return@LaunchedEffect
        val streamUrl = uiState.streamUrl ?: return@LaunchedEffect
        val playMethod = uiState.playMethod ?: return@LaunchedEffect

        val isLocalMedia = streamUrl.startsWith("file://") || streamUrl.startsWith("content://")
        val effectiveStreamUrl = streamUrl
        val plan = uiState.playbackPlan
        val delivery = plan?.delivery ?: uiState.delivery

        val mediaSpec = VideoPlayerMediaSpec(
            contentId = uiState.contentId,
            mountToken = uiState.mediaMountGeneration,
            streamUrl = effectiveStreamUrl,
            playMethod = playMethod,
            delivery = delivery,
            serverUrl = uiState.serverUrl,
            container = uiState.container,
            subtitles = subtitlesForVideoMediaMount(
                subtitles = uiState.subtitleTracks,
                playbackPlan = plan,
                subtitleIdentity = uiState.localSubtitleMountIdentity
                    ?: uiState.committedSubtitleIdentity,
            ),
            title = uiState.title.ifBlank { null },
            subtitle = uiState.displaySubtitle(context).ifBlank { null },
            artworkUrl = uiState.artworkUrl,
            startPositionSeconds = uiState.startPosition,
            timelineOffsetSeconds = plan?.timeline?.timelineOffsetSeconds ?: 0.0,
            durationSeconds = viewModel.uiState.value.duration,
            audioPassthroughCodecs = if (!isLocalMedia) {
                plan.validatedPassthroughCodecs()
            } else {
                emptyList()
            },
            requestHeaders = if (!isLocalMedia) uiState.requestHeaders else emptyMap(),
            authorizedMediaOriginSessionId = uiState.authorizedMediaOriginSessionId.takeIf { !isLocalMedia },
            expectedDynamicRange = plan?.source?.hdrFormat,
            expectedColorRange = plan.validatedColorRangeFallback(),
            transformations = plan?.executableMedia3ClientTransformations().orEmpty(),
            runtimeCorrections = plan?.runtimeCorrections.orEmpty(),
            activeClaims = plan?.activeOriginalHttpClaims().orEmpty(),
            // Watch Party playback stays on the saved address, but on a Direct-only device.
            allowsLocalRoute = streamMayTakeLocalRoute(inWatchParty = inRoom, plan),
            plannedBitrateBps = if (!isLocalMedia) plannedProgressiveBitrateBps(plan, delivery) else null,
        )
        viewModel.onSubtitleMediaMountChanging()
        // The same plan, remounted: its coming wait is a reload, not a stall.
        viewModel.bufferingQualityAdapter.markReload()
        backend.refresh(mediaSpec)
        viewModel.onSubtitleMediaMountApplied(MobileSubtitleMount(uiState.mediaMountGeneration, uiState.subtitleRefreshNonce))
        viewModel.onSubtitleCuesMounted(uiState.subtitleCueRevisions)
    }

    // Sync play/pause from ViewModel to player without reclassifying this
    // programmatic write as a MediaSession/user room command.
    LaunchedEffect(mediaController, uiState.isPaused, playWhenReadyReconciliationGate) {
        val controller = mediaController ?: return@LaunchedEffect
        val desired = remoteEngine.plays()
        if (controller.playWhenReady != desired) {
            if (playWhenReadyReconciliationGate.requestProgrammaticChange(desired)) {
                controller.playWhenReady = desired
            }
        }
    }

    // MediaController's callbacks have no media identity and arrive over async
    // Binder IPC after mount switches. Route first-frame, track preflight, and
    // player errors through the in-process ExoPlayer AnalyticsListener so each
    // callback carries the immutable mount token of the item that produced it.
    DisposableEffect(sessionPlayer) {
        val player = sessionPlayer as? ExoPlayer
        if (player == null) {
            onDispose { }
        } else {
            val preflight = PlaybackPreflightListener(
                detector = capabilityDetector,
                isCurrentMount = { mountToken ->
                    mountToken == viewModel.uiState.value.mediaMountGeneration
                },
                onUnsupportedForMount = { verdict, mountToken ->
                    viewModel.onUnsupportedPlayback(verdict, mountToken)
                },
                plannedRoute = {
                    val plan = viewModel.uiState.value.playbackPlan
                    plannedVideoRouteFor(
                        decisionReason = plan?.decisionTrace?.firstOrNull(),
                        effectiveDynamicRange = plan?.source?.hdrFormat,
                        clientTransformations = plan?.executableMedia3ClientTransformations().orEmpty(),
                    )
                },
            )
            val listener = object : VideoPlaybackAnalyticsListener {
                override fun onTracksChanged(
                    eventTime: AnalyticsListener.EventTime,
                    tracks: Tracks,
                ) {
                    val mountToken = eventTime.videoMountToken() ?: return
                    preflight.onTracksForMount(mountToken, tracks)
                    publishMobileAudioSnapshot(
                        tracks,
                        channelMount = if (channel != null) viewModel.uiState.value.mediaMountGeneration else null,
                        rendererMount = mountToken,
                        publish = viewModel::onMountedAudioChanged,
                    )
                }

                // Runtime errors (decoder init, source, mid-stream IO) walk the
                // same recovery ladder as preflight failures — attributed to the
                // immutable mount token of the MediaItem/period that failed.
                override fun onPlayerError(
                    eventTime: AnalyticsListener.EventTime,
                    error: PlaybackException,
                ) {
                    fun hasStartupTransformStuckEvidence(mountGeneration: Long): Boolean {
                        val live = viewModel.uiState.value
                        val mountKey = live.sessionId?.let { sessionId ->
                            mountedPlaybackKey(sessionId, live.streamUrl, live.playbackPlan, mountGeneration)
                        }
                        return mountKey != null &&
                            startupStallDetector.hasClientTransformStartupStuckEvidence(
                                sessionKey = mountKey,
                                nowMs = SystemClock.elapsedRealtime(),
                            )
                    }
                    when (val attribution = eventTime.playerErrorMountAttribution(error)) {
                        is PlayerErrorMountAttribution.Attributed -> {
                            viewModel.onPlayerError(
                                error,
                                servicePlayer = player,
                                mediaMountGeneration = attribution.mountToken,
                                videoTransformStuckAtStartup = hasStartupTransformStuckEvidence(attribution.mountToken),
                            )
                        }
                        PlayerErrorMountAttribution.Unattributed -> {
                            if (!exitRequested && viewModel.mountedSubtitleMount.value != null) {
                                viewModel.onPlayerError(
                                    error,
                                    servicePlayer = player,
                                    mediaMountGeneration = null,
                                    videoTransformStuckAtStartup = hasStartupTransformStuckEvidence(
                                        viewModel.uiState.value.mediaMountGeneration,
                                    ),
                                )
                            }
                        }
                        PlayerErrorMountAttribution.StaleEvictedPeriod,
                        PlayerErrorMountAttribution.ForeignMediaItem,
                        -> Unit
                    }
                }

                override fun onRenderedFirstFrame(
                    eventTime: AnalyticsListener.EventTime,
                    output: Any,
                    renderTimeMs: Long,
                ) {
                    val mountToken = eventTime.videoMountToken() ?: return
                    if (mountToken != viewModel.uiState.value.mediaMountGeneration) return
                    startupStallDetector.onFirstFrameRendered()
                    postResumeStallDetector.onFirstFrameRendered()
                    viewModel.onFirstVideoFrameRendered(mountToken, player.renderedVideoFrames())
                }

                // Audio renders no frame, so a mount with audio and no video
                // ends its first load when it plays. A video mount waits for
                // its frame: audio can start ahead of a wedged video decoder.
                override fun onIsPlayingChanged(eventTime: AnalyticsListener.EventTime, isPlaying: Boolean) {
                    if (!isPlaying) return
                    val mountToken = eventTime.videoMountToken() ?: return
                    val tracks = player.currentTracks
                    if (tracks.containsType(C.TRACK_TYPE_VIDEO) || !tracks.containsType(C.TRACK_TYPE_AUDIO)) return
                    viewModel.onAudioOnlyPlaybackStarted(mountToken)
                }
            }
            player.addAnalyticsListener(listener)
            onDispose { player.removeAnalyticsListener(listener) }
        }
    }

    // The buffering-quality controller reads the player that renders the plan:
    // its states for stalls, and its loads for whether data is still arriving.
    DisposableEffect(sessionPlayer) {
        val detach = (sessionPlayer as? ExoPlayer)?.let(viewModel.bufferingQualityAdapter::attach)
        onDispose { detach?.invoke() }
    }

    // Player event listener to feed state back to ViewModel + track video size for PiP
    DisposableEffect(mediaController, videoBackend, playWhenReadyReconciliationGate) {
        val controller = mediaController
        if (controller == null) {
            onDispose { }
        } else {
            val listener = object : Player.Listener {
                private fun currentMountKey(): String? {
                    val live = viewModel.uiState.value
                    return live.sessionId?.let { sessionId ->
                        mountedPlaybackKey(sessionId, live.streamUrl, live.playbackPlan, live.mediaMountGeneration)
                    }
                }

                fun restoreCommittedPlayState() {
                    val committed = remoteEngine.plays()
                    if (controller.playWhenReady != committed &&
                        playWhenReadyReconciliationGate.requestProgrammaticChange(committed)
                    ) controller.playWhenReady = committed
                }

                override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                    if (!playWhenReady) {
                        currentMountKey()?.let(postResumeStallDetector::onPauseOrSuppression)
                    }
                    val provenance = playWhenReadyReconciliationGate
                        .onPlayWhenReadyChanged(playWhenReady, reason)
                    provenance.followUpProgrammaticValue?.let { controller.playWhenReady = it }
                    if (channel != null) {
                        if (provenance.shouldReconcile && viewModel.uiState.value.isPaused == playWhenReady &&
                            channel.onSystemPress(playWhenReady)
                        ) restoreCommittedPlayState() else viewModel.takeOutsidePlayPause(playWhenReady, provenance)
                        return
                    }
                    val pressed = remoteEngine.pressed(playWhenReady)
                    if (watchParty == null && provenance.shouldReconcile &&
                        (pressed == null || devices.transport(viewModel.uiState.value.sessionId, pressed))
                    ) {
                        // A headset or lock-screen button asks the group. Keep the committed
                        // state until its scheduled play or pause arrives.
                        restoreCommittedPlayState()
                        return
                    }
                    val party = watchParty
                    if (party == null) {
                        // Media3 reports a lost sound also while it is paused.
                        if (!playWhenReady &&
                            (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS ||
                                reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY)
                        ) viewModel.onSoundLost()
                        // Play must act on what the player is really doing with
                        // this screen's stream. A screen being replaced stops
                        // its own, and that says nothing about this one.
                        // A group plays on when this device loses its sound:
                        // the remote engine keeps that, and it is no pause.
                        val lostSoundInGroup = !provenance.shouldReconcile &&
                            devices.state.value.isGroupedOn(viewModel.uiState.value.contentId)
                        if (provenance.isOutside && !lostSoundInGroup && !exitRequested && reportsOwnPlayWhenReady(
                                player = activePlayerHolder.player.value,
                                playWhenReady = playWhenReady,
                                // The finished item behind Up Next is still this screen's own.
                                hasMounted = viewModel.mountedSubtitleMount.value != null ||
                                    viewModel.uiState.value.finishedBehindUpNext,
                                activeMountInstanceId = latestVideoBackend?.activeMountInstanceId,
                            )
                        ) {
                            viewModel.onOutsidePlayPause(
                                paused = !playWhenReady,
                                byViewer = provenance.shouldReconcile,
                            )
                            // Play over a finished item moves on instead.
                            if (playWhenReady && viewModel.uiState.value.isPaused) restoreCommittedPlayState()
                        }
                        return
                    }
                    // Audio focus loss and a noisy route pause this device
                    // only. The room hears nothing until the viewer resumes.
                    if (!playWhenReady &&
                        (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS ||
                            reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY)
                    ) {
                        sampleRoomEngine(controller)
                        viewModel.beginRoomSuspension(PlayerViewModel.RoomSuspensionReason.AudioFocus)
                        return
                    }
                    if (!provenance.shouldReconcile) {
                        sampleRoomEngine(controller)
                        return
                    }
                    // A notification, headset, or Assistant play/pause: ask
                    // the room, then restore the room's state locally until
                    // its command arrives.
                    requestRoomPlayPause(party, pause = !playWhenReady)
                    val authoritative = !viewModel.uiState.value.isPaused
                    if (controller.playWhenReady != authoritative &&
                        playWhenReadyReconciliationGate.requestProgrammaticChange(authoritative)
                    ) {
                        controller.playWhenReady = authoritative
                    }
                    // Sample only after the restore (the controller masks it
                    // at once), so a report never carries the outside change.
                    sampleRoomEngine(controller)
                }

                override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) {
                    if (playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE) {
                        currentMountKey()?.let(postResumeStallDetector::onPauseOrSuppression)
                    }
                    if (watchParty == null) return
                    val reason = PlayerViewModel.RoomSuspensionReason.TransientAudioFocus
                    if (playbackSuppressionReason ==
                        Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS
                    ) {
                        viewModel.beginRoomSuspension(reason)
                    } else {
                        viewModel.endRoomSuspension(reason)
                    }
                }

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    viewModel.onPlayingChanged(isPlaying)
                    if (watchParty != null) sampleRoomEngine(controller)
                    currentMountKey()?.let { key ->
                        postResumeStallDetector.onIsPlayingChanged(
                            sessionKey = key,
                            isPlaying = isPlaying,
                            playWhenReady = controller.playWhenReady,
                            isSuppressed = controller.playbackSuppressionReason !=
                                Player.PLAYBACK_SUPPRESSION_REASON_NONE,
                        )
                    }
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    viewModel.onBufferingChanged(playbackState == Player.STATE_BUFFERING)
                    if (watchParty != null) sampleRoomEngine(controller)
                    // Play on a player with nothing queued also ends at once.
                    if (playbackState == Player.STATE_ENDED && controller.mediaItemCount > 0) {
                        clearTouchLock()
                        viewModel.onPlayingChanged(false)
                        // F2 fallback: surface (or upgrade) the Up Next card if
                        // no credits/prompt-seconds crossing fired first.
                        viewModel.onApproachingEnd(videoEnded = true, servicePlayer = sessionPlayer)
                    }
                }

                override fun onPositionDiscontinuity(
                    oldPosition: Player.PositionInfo,
                    newPosition: Player.PositionInfo,
                    reason: Int,
                ) {
                    // Undo outside room seeks before publishing the engine
                    // position. applyRoomSeek marks the restore pending
                    // synchronously, so a host cannot report the unaccepted
                    // target while the Media3 seek travels back to the service.
                    //
                    // The session passes these positions on as the player
                    // gave them: they are the stream's, unlike its getters.
                    val party = watchParty
                    val newPositionMs = newPosition.positionMs
                    if (party == null && reason == Player.DISCONTINUITY_REASON_SEEK &&
                        oldPosition.mediaItemIndex == newPosition.mediaItemIndex &&
                        issuedSeeks.isExternal(newPositionMs)
                    ) {
                        if (channel != null) channel.onSystemSeek() else devices.transport(
                            viewModel.uiState.value.sessionId, "seek",
                            viewModel.sourceSecondsForPlayerMs(newPositionMs),
                        )
                    }
                    if (party != null &&
                        reason == Player.DISCONTINUITY_REASON_SEEK &&
                        issuedSeeks.isExternal(newPositionMs) &&
                        !viewModel.isRoomMediaMounting()
                    ) {
                        party.onExternalSeek(
                            fromSeconds = viewModel.sourceSecondsForPlayerMs(oldPosition.positionMs),
                            toSeconds = viewModel.sourceSecondsForPlayerMs(newPositionMs),
                        ) { restoreSeconds -> viewModel.applyRoomSeek(restoreSeconds) }
                    }
                    // Publish the actual engine position before the display
                    // update can clear seekPending for a landed restore.
                    if (party != null) sampleRoomEngine(controller)
                    // Media3 emits this for completed seeks even while paused,
                    // when onIsPlayingChanged and playback-state callbacks can
                    // remain silent. Publish the settled engine position now.
                    // Emptying the player, or another screen's title on it, is a
                    // jump as well, but not to where the viewer is in this one.
                    val stream = ownStream() ?: return
                    viewModel.onPositionChanged(
                        newPositionMs,
                        stream.duration,
                        stream.bufferedPosition.coerceAtLeast(0L),
                        fromSeek = reason == Player.DISCONTINUITY_REASON_SEEK ||
                            reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT,
                    )
                }

                override fun onVideoSizeChanged(size: VideoSize) {
                    if (size.width > 0 && size.height > 0) {
                        pictureInPictureVideoWidth = size.width
                        pictureInPictureVideoHeight = size.height
                        val pixelAspect = size.pixelWidthHeightRatio.takeIf { it > 0f } ?: 1f
                        codedVideoAspect = size.width.toFloat() / size.height * pixelAspect
                        // Pull frame rate off the selected video track; phone
                        // panels with multiple refresh rates switch to
                        // content-matching (seamless only — see ExoPlayer's
                        // VIDEO_CHANGE_FRAME_RATE_STRATEGY_ONLY_IF_SEAMLESS).
                        val frameRate = controller.currentTracks.groups
                            .firstOrNull {
                                it.type == androidx.media3.common.C.TRACK_TYPE_VIDEO && it.isSelected
                            }
                            ?.let { g ->
                                val mg = g.mediaTrackGroup
                                if (mg.length > 0) mg.getFormat(0).frameRate else 0f
                            } ?: 0f
                        if (frameRate > 0f) {
                            refreshRateMatcher.applyForFrameRate(frameRate)
                        }
                    }
                }

                override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
                    publishMobileAudioSnapshot(
                        tracks,
                        channelMount = if (channel != null && sessionPlayer is ExoPlayer) {
                            viewModel.uiState.value.mediaMountGeneration
                        } else null,
                        rendererMount = null,
                        publish = viewModel::onMountedAudioChanged,
                    )
                    // Re-apply the subtitle selection once track groups resolve:
                    // after the subtitle-refresh rebuild the selection effect has
                    // already fired (against the OLD tracks), so without this the
                    // auto-selected downloaded/AI track never engages. Reads the
                    // live VM state — `uiState` here can be a stale closure capture.
                    val mount = viewModel.mountedSubtitleMount.value
                    val backend = videoBackend ?: return
                    if (!viewModel.isCurrentSubtitleMount(mount)) return
                    val currentTracks = backend.player.currentTracks
                    viewModel.onMountedTextTracksChanged(
                        mount = mount,
                        present = currentTracks.containsType(androidx.media3.common.C.TRACK_TYPE_TEXT),
                        renderable = renderableMountedTextTracks(currentTracks),
                    )
                    // A downloaded file's own text tracks are only known now;
                    // this completes its subtitle menu and runs auto-selection
                    // before the selection below reads the live state.
                    viewModel.onLocalMediaTracksChanged(
                        mediaId = backend.player.currentMediaItem?.mediaId,
                        textTracks = renderableMountedTextTracks(currentTracks),
                        hasTracks = !currentTracks.isEmpty,
                    )
                    val liveState = viewModel.uiState.value
                    val pendingIdentity = liveState.localSubtitleMountIdentity
                    val targetIdentity = pendingIdentity ?: liveState.committedSubtitleIdentity
                    val accepted = backend.selectMountedSubtitle(identity = targetIdentity)
                    val selected = isSubtitleSelected(currentTracks, targetIdentity)
                    if (selected) viewModel.onMountedSubtitleSelected()
                    if (pendingIdentity != null) {
                        // Off is applied with no text track selected, which
                        // `selected` above never reports.
                        val applied = isSubtitleSelectionApplied(currentTracks, pendingIdentity)
                        viewModel.onPendingSubtitleMountResult(
                            mount = mount,
                            identity = pendingIdentity,
                            selected = applied,
                            snapshotKey = media3TextTrackSnapshotKey(currentTracks),
                            settled = backend.player.playbackState == Player.STATE_READY && (applied || !accepted),
                        )
                    }
                }
            }
            controller.addListener(listener)
            onDispose { controller.removeListener(listener) }
        }
    }

    // Position ticker. It samples mounted media while paused too, so a paused
    // seek settles within 500ms even on devices that omit a
    // position-discontinuity callback. It keeps running while the phone is
    // locked or another app is in front, because the sound does too and
    // progress is saved from these samples.
    LaunchedEffect(mediaController) {
        if (mediaController == null) return@LaunchedEffect
        while (isActive) {
            samplePosition()
            delay(500)
        }
    }

    LaunchedEffect(
        mediaController,
        uiState.sessionId,
        uiState.streamUrl,
        uiState.playMethod,
        uiState.playbackPlan?.decisionTrace?.size,
        uiState.mediaMountGeneration,
    ) {
        val controller = mediaController ?: return@LaunchedEffect
        val stream = streamPlayer() ?: return@LaunchedEffect
        val sessionId = uiState.sessionId ?: return@LaunchedEffect
        val streamUrl = uiState.streamUrl ?: return@LaunchedEffect
        val sessionKey = mountedPlaybackKey(sessionId, streamUrl, uiState.playbackPlan, uiState.mediaMountGeneration)
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            postResumeStallDetector.onSamplingStarted(sessionKey)
            while (isActive) {
                val decoderCounters = (sessionPlayer as? androidx.media3.exoplayer.ExoPlayer)
                    ?.updatedVideoDecoderCounters()
                viewModel.bufferingQualityAdapter.sampleBuffer(
                    nowMs = SystemClock.elapsedRealtime(),
                    bufferedPositionMs = stream.bufferedPosition.coerceAtLeast(0L),
                )
                val reason = startupStallDetector.sample(
                    sessionKey = sessionKey,
                    nowMs = SystemClock.elapsedRealtime(),
                    playWhenReady = controller.playWhenReady,
                    isPlaying = controller.isPlaying,
                    isBuffering = controller.playbackState == Player.STATE_BUFFERING,
                    currentPositionMs = stream.currentPosition.coerceAtLeast(0L),
                    bufferedPositionMs = stream.bufferedPosition.coerceAtLeast(0L),
                    decoderInputBufferCount = decoderCounters?.queuedInputBufferCount ?: 0,
                    decoderRenderedOutputBufferCount = decoderCounters?.renderedOutputBufferCount ?: 0,
                    decoderSkippedOutputBufferCount = decoderCounters?.skippedOutputBufferCount ?: 0,
                    decoderDroppedBufferCount = decoderCounters?.droppedBufferCount ?: 0,
                )
                // A slow plan that is still receiving data belongs to the
                // buffering-quality controller: no same-plan reopen and no
                // failure replan, and this loop keeps sampling.
                if (reason != null &&
                    viewModel.bufferingQualityAdapter.ownsStartupStall(
                        reason = reason,
                        nowMs = SystemClock.elapsedRealtime(),
                        controllerEnabled = viewModel.bufferingQualityEnabled,
                    )
                ) {
                    Log.i(
                        TAG,
                        "startup_stall owned_by=${if (viewModel.bufferingQualityAdapter.transportTroubleActive) "outage" else "buffering_quality"} " +
                            "classification=${reason.classification} " +
                            "stalled_for_ms=${reason.stalledForMs}",
                    )
                    startupStallDetector.onStallHandedOff(SystemClock.elapsedRealtime())
                } else if (reason != null) {
                    Log.i(TAG, "Startup stall fallback: $reason")
                    viewModel.onUnsupportedPlayback(reason, uiState.mediaMountGeneration, sessionPlayer)
                    return@repeatOnLifecycle
                }
                val sanitizedSamples = PlaybackRuntimeCorrectionMetrics.consumeDolbyVisionHdr10PlusSamples()
                if (sanitizedSamples > 0 && !dvSanitizerReported) {
                    dvSanitizerReported = true
                    viewModel.onRuntimeCorrection(
                        event = "runtime_correction_applied",
                        correctionId = "client_dv8_hdr10plus_sanitizer_v1",
                        stage = "sample_sanitized",
                        details = mapOf("sample_count" to sanitizedSamples.toString()),
                    )
                }
                when (val recovery = postResumeStallDetector.sample(
                    sessionKey = sessionKey,
                    nowMs = SystemClock.elapsedRealtime(),
                    playWhenReady = controller.playWhenReady,
                    isPlaying = controller.isPlaying,
                    isReady = controller.playbackState == Player.STATE_READY,
                    currentPositionMs = stream.currentPosition.coerceAtLeast(0L),
                    durationMs = stream.duration.coerceAtLeast(0L),
                    renderedOutputBufferCount = decoderCounters?.renderedOutputBufferCount,
                    decoderCountersToken = decoderCounters,
                )) {
                    PostResumeVideoStallDetector.Signal.SeekBack -> {
                        val target = (stream.currentPosition - PostResumeVideoStallDetector.SEEK_BACK_MS)
                            .coerceAtLeast(0L)
                        issuedSeeks.note(target)
                        stream.seekTo(target)
                        viewModel.onRuntimeCorrection(
                            "runtime_correction_applied",
                            "client_post_resume_video_recovery_v1",
                            "nonzero_seek",
                        )
                    }
                    PostResumeVideoStallDetector.Signal.Reprepare -> {
                        val position = stream.currentPosition.coerceAtLeast(0L)
                        val resume = controller.playWhenReady
                        controller.stop()
                        playerViewRef?.player = null
                        surfaceRecoveryGeneration++
                        issuedSeeks.note(position)
                        stream.seekTo(position)
                        controller.prepare()
                        if (resume) controller.play()
                        viewModel.onRuntimeCorrection(
                            "runtime_correction_applied",
                            "client_surface_recovery_v1",
                            "codec_surface_reprepare",
                        )
                    }
                    is PostResumeVideoStallDetector.Signal.Recovered -> viewModel.onRuntimeCorrection(
                        "runtime_correction_succeeded",
                        recovery.correctionId,
                        "rendered_frame_progress",
                    )
                    is PostResumeVideoStallDetector.Signal.Failed -> viewModel.onRuntimeCorrection(
                        "runtime_correction_failed",
                        recovery.correctionId,
                        "bounded_recovery_exhausted",
                    )
                    null -> Unit
                }
                delay(1_000)
            }
        }
    }

    // The decoder's output range, for subtitle brightness. A reading from a
    // mount other than the backend's current one counts as unknown. It is
    // keyed by the generation actually mounted, as the base-layer check below
    // is: between a new plan and its mount, the outgoing decoder still
    // reports, and the live generation already names the next item.
    LaunchedEffect(videoBackend) {
        val backend = videoBackend ?: return@LaunchedEffect
        backend.decodedDynamicRange.collect { sample ->
            viewModel.subtitleBrightnessState.onDecodedDynamicRange(
                sample.rangeFor(backend.activeMountInstanceId),
                viewModel.mountedSubtitleMount.value?.generation,
            )
        }
    }

    // A plan that promised a Dolby Vision base-layer route is
    // only valid while an ordinary HEVC or AV1 decoder is reading the stream. The
    // renderer reports the decoder it actually opened; anything else becomes
    // a typed replan rather than an unverified presentation.
    LaunchedEffect(videoBackend) {
        val backend = videoBackend ?: return@LaunchedEffect
        backend.baseLayerDecoderMismatch.collect { mismatch ->
            if (mismatch == null) return@collect
            val activeMountId = backend.activeMountInstanceId ?: return@collect
            if (mismatch.mountInstanceId != activeMountId) return@collect
            val generation = viewModel.mountedSubtitleMount.value?.generation ?: return@collect
            if (mismatch.mountToken != null && mismatch.mountToken != generation) return@collect
            val live = viewModel.uiState.value
            if (live.mediaMountGeneration != generation) return@collect
            val plan = live.playbackPlan
            viewModel.onUnsupportedPlayback(
                org.siloserver.silo.common.player.Playability.DvBaseLayerDecoderUnavailable(
                    decoderName = mismatch.decoderName,
                    baseRange = plan?.source?.hdrFormat.orEmpty(),
                    promisedProfile = mismatch.profile,
                ),
                generation,
            )
        }
    }

    // User/app seeks are explicit commands from the ViewModel. Progress
    // samples update uiState.position for display only and must never feed
    // back into a seek. They go to the player itself: a seek through the
    // MediaController is one from outside, which comes back as a request.
    LaunchedEffect(sessionPlayer) {
        val player = sessionPlayer ?: return@LaunchedEffect
        viewModel.seekRequests.collect { posSec ->
            val targetMs = (posSec * 1000).toLong()
            issuedSeeks.note(targetMs)
            player.seekTo(targetMs)
        }
    }

    // Room and remote seeks remain on a separate channel so they stay
    // unconditional and easy to reason about.
    LaunchedEffect(sessionPlayer) {
        val player = sessionPlayer ?: return@LaunchedEffect
        viewModel.immediateSeeks.collect { posSec ->
            val targetMs = (posSec * 1000).toLong()
            issuedSeeks.note(targetMs)
            player.seekTo(targetMs)
        }
    }

    val skipBy: (Double) -> Unit = { delta ->
        val live = viewModel.uiState.value
        val origin = devices.relativeSeekOrigin(live.sessionId, live.position)
        val target = roomSkipTarget(origin, delta, live.duration)
        if (!devices.transport(live.sessionId, "seek", target)) viewModel.onSkipBy(delta)
    }
    // Seeks from the lock screen, notification, headset and picture-in-picture
    // are the viewer's: a party asks its room, a Remote group its leader, and
    // otherwise the ViewModel can reach any part of the title, not just the
    // stream that is playing. The ticker's last sample can be half a second
    // old, so take one first: a skip counts from the last position the
    // ViewModel saw.
    DisposableEffect(videoSeekRouter, viewModel, watchParty, devices) {
        val handler = object : VideoSeekRouter.Handler {
            override fun seek(titleSeconds: Double): Boolean {
                if (watchParty != null) {
                    watchParty.requestSeek(titleSeconds)
                } else {
                    samplePosition()
                    if (!devices.transport(viewModel.uiState.value.sessionId, "seek", titleSeconds)) {
                        viewModel.onSeek(titleSeconds)
                    }
                }
                return true
            }

            override fun skip(deltaSeconds: Double): Boolean {
                if (watchParty != null) return false
                samplePosition()
                skipBy(deltaSeconds)
                return true
            }
        }
        videoSeekRouter.register(handler)
        onDispose { videoSeekRouter.unregister(handler) }
    }

    // Party only: sample the engine often enough that the room sees where
    // the player really is. The display ticker above is too coarse for the
    // binding's 0.1-0.4 s drift decisions and stays as it is.
    LaunchedEffect(mediaController, lifecycleOwner, watchParty) {
        val controller = mediaController ?: return@LaunchedEffect
        if (watchParty == null) return@LaunchedEffect
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (isActive) {
                if (controller.mediaItemCount > 0) sampleRoomEngine(controller)
                delay(ROOM_ENGINE_SAMPLE_MS)
            }
        }
    }

    // Closing the picture-in-picture window leaves the player; expanding it
    // plays on. Both only end the mode, so what the activity does next tells them
    // apart: closing stops it, before or after the mode ends depending on the
    // Android version. Plain listeners, since Compose runs no effects while the
    // activity is stopped.
    DisposableEffect(activity) {
        val host = activity as? ComponentActivity
        var leftPictureInPicture = false
        fun exitIfClosed() {
            if (!leftPictureInPicture || host == null || host.isChangingConfigurations) return
            if (host.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
            leftPictureInPicture = false
            exitPlayer()
        }
        val modeListener = Consumer<PictureInPictureModeChangedInfo> { info ->
            // Android 10 and 11 can report the end after the expanded player has resumed.
            leftPictureInPicture = !info.isInPictureInPictureMode &&
                host?.lifecycle?.currentState != Lifecycle.State.RESUMED
            exitIfClosed()
        }
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> leftPictureInPicture = false
                Lifecycle.Event.ON_STOP -> exitIfClosed()
                else -> Unit
            }
        }
        host?.addOnPictureInPictureModeChangedListener(modeListener)
        host?.lifecycle?.addObserver(observer)
        onDispose {
            host?.removeOnPictureInPictureModeChangedListener(modeListener)
            host?.lifecycle?.removeObserver(observer)
        }
    }

    // Party only: leaving the app is a local suspension. Playback stops, the
    // room hears nothing, and returning re-syncs to the room.
    DisposableEffect(lifecycleOwner, watchParty, mediaController, playWhenReadyReconciliationGate) {
        if (watchParty == null) {
            onDispose { }
        } else {
            val observer = LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_STOP -> if (activity?.isChangingConfigurations != true) {
                        viewModel.beginRoomSuspension(PlayerViewModel.RoomSuspensionReason.Background)
                        mediaController?.let { controller ->
                            if (controller.playWhenReady &&
                                playWhenReadyReconciliationGate.requestProgrammaticChange(false)
                            ) {
                                controller.playWhenReady = false
                            }
                        }
                    }
                    Lifecycle.Event.ON_START ->
                        viewModel.endRoomSuspension(PlayerViewModel.RoomSuspensionReason.Background)
                    else -> Unit
                }
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
        }
    }

    // Handle subtitle selection
    LaunchedEffect(
        videoBackend,
        uiState.subtitleTracks,
        uiState.selectedSubtitleIndex,
        uiState.committedSubtitleIdentity,
        uiState.localSubtitleMountIdentity,
        uiState.mediaMountGeneration,
        mountedSubtitleMount,
    ) {
        val backend = videoBackend ?: return@LaunchedEffect
        val mount = mountedSubtitleMount
        if (!viewModel.isCurrentSubtitleMount(mount)) return@LaunchedEffect
        // Tracks published before this mount was applied reached no callback for it.
        viewModel.onMountedTextTracksChanged(
            mount = mount,
            present = backend.player.currentTracks.containsType(androidx.media3.common.C.TRACK_TYPE_TEXT),
            renderable = renderableMountedTextTracks(backend.player.currentTracks),
        )
        val pendingIdentity = uiState.localSubtitleMountIdentity
        val targetIdentity = pendingIdentity ?: uiState.committedSubtitleIdentity
        val selectedIndex = resolveMobileSubtitleOrdinal(targetIdentity, uiState.subtitleTracks)
            ?: uiState.selectedSubtitleIndex
        if (targetIdentity is SubtitleIdentity.ServerBurnIn) {
            // Burn-in pixels are already part of the video stream. Keep the
            // Media3 text renderer explicitly disabled and never manufacture
            // an empty sidecar entry or refresh the mounted MediaItem.
            backend.selectMountedSubtitle(identity = SubtitleIdentity.Off)
        } else if (targetIdentity.requiresMountedMobileSelection()) {
            backend.selectMountedSubtitle(identity = targetIdentity)
            if (pendingIdentity != null) {
                viewModel.onPendingSubtitleMountResult(
                    mount = mount,
                    identity = pendingIdentity,
                    selected = isSubtitleSelected(backend.player.currentTracks, targetIdentity),
                    snapshotKey = media3TextTrackSnapshotKey(backend.player.currentTracks),
                    // This composition-side attempt can race Media3's first
                    // text-track publication. Only onTracksChanged callbacks
                    // provide settlement evidence; the adapter then requires
                    // the same non-empty snapshot twice before failing.
                    settled = false,
                )
            }
        } else {
            backend.selectSubtitle(subtitleTrackEntry(uiState.subtitleTracks, selectedIndex))
            if (pendingIdentity == SubtitleIdentity.Off) {
                // Off ahead of its replan: a local switch on the playing stream.
                viewModel.onPendingSubtitleMountResult(
                    mount = mount,
                    identity = pendingIdentity,
                    selected = isSubtitleSelectionApplied(backend.player.currentTracks, pendingIdentity),
                    snapshotKey = media3TextTrackSnapshotKey(backend.player.currentTracks),
                    settled = false,
                )
            }
        }
    }

    LaunchedEffect(
        activity,
        mediaController,
        pictureInPictureEnabled,
        uiState.streamUrl,
        uiState.isLoading,
        uiState.error,
        uiState.isPlaying,
        uiState.isPaused,
        pictureInPictureVideoWidth,
        pictureInPictureVideoHeight,
        pictureInPictureSourceRect,
    ) {
        pictureInPictureCoordinator.updatePlaybackState(
            activity = activity,
            surface = SiloPictureInPictureSurface.Mobile,
            state = SiloPictureInPicturePlaybackState(
                // A party never enters picture-in-picture (D7).
                enabled = pictureInPictureEnabled && !inRoom,
                videoActive = uiState.streamUrl != null && uiState.error == null,
                isPlaying = uiState.isPlaying && !uiState.isPaused,
                videoWidth = pictureInPictureVideoWidth,
                videoHeight = pictureInPictureVideoHeight,
                sourceRectHint = pictureInPictureSourceRect,
            ),
        )
    }

    DisposableEffect(activity) {
        onDispose {
            pictureInPictureCoordinator.clearPlaybackState(activity, SiloPictureInPictureSurface.Mobile)
        }
    }

    // One spinner for the whole load: the session request (also one that keeps
    // the old picture up, such as a version switch or Next Up), the player's
    // first buffer, a rebuffer, and an outage the player itself can't see.
    // Hoisted here so it carries across the loading branch giving way to the
    // video.
    val spinnerVisible = rememberPlayerSpinnerVisible(
        uiState.isLoading ||
            uiState.isBuffering ||
            sessionState is SessionState.Reconnecting ||
            devices.isCueing(remotePlayback?.attempt),
    )

    // UI
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .onGloballyPositioned { coordinates ->
                val bounds = coordinates.boundsInWindow()
                val next = Rect(
                    bounds.left.roundToInt(),
                    bounds.top.roundToInt(),
                    bounds.right.roundToInt(),
                    bounds.bottom.roundToInt(),
                )
                if (playerRootBounds != next) playerRootBounds = next
            },
    ) {
        if (uiState.isLoading && uiState.streamUrl == null) {
            if (channel == null && spinnerVisible) {
                PlayerLoadingSpinner(modifier = Modifier.align(Alignment.Center))
            }
        } else if (uiState.error != null) {
            val error = uiState.error
            PlayerErrorView(
                message = error?.text() ?: stringResource(CommonR.string.player_error_unknown),
                actions = when {
                    // A fresh probe and reload, or an attempt that skips the probe.
                    uiState.serverUnreachable -> listOf(
                        PlayerErrorAction(stringResource(CommonR.string.common_retry), viewModel::retryServerReachability),
                        PlayerErrorAction(
                            stringResource(CommonR.string.player_tryAnyway),
                            viewModel::playIgnoringServerReachability,
                        ),
                    )
                    // The chosen download is gone: streaming starts only on the viewer's word.
                    error == PlayerViewModel.DOWNLOAD_REMOVED_MESSAGE -> listOf(
                        PlayerErrorAction(
                            stringResource(CommonR.string.detail_offlineChoice_stream),
                            viewModel::streamRemovedDownload,
                        ),
                    )
                    // Silo rule 5: a Direct-only device that cannot play offers the one-tap switch.
                    error is PlayerMessage.DirectUnavailable -> listOf(
                        PlayerErrorAction(
                            stringResource(CommonR.string.player_error_switchToAutomatic),
                            viewModel::switchToAutomatic,
                        ),
                    )
                    error == uiState.finalError || error == PlayerViewModel.DAMAGED_VIDEO -> emptyList()
                    else -> listOf(PlayerErrorAction(stringResource(CommonR.string.common_retry), viewModel::retry))
                },
                onGoBack = { exitPlayer() },
                onOpenPartyPanel = if (inRoom) ({ partyPanelVisible = true }) else null,
            )
        } else {
            val controller = mediaController
            val videoGravity by viewModel.videoGravity.collectAsState()
            // Left edge of a docked player menu (root px), null when none is
            // open. The subtitle canvas pads its right side by the overlap so
            // cues re-center in the picture that is still visible.
            var dockedMenuEdgePx by remember { mutableStateOf<Float?>(null) }
            var controlsReach by remember { mutableIntStateOf(0) }
            var controlsTopReach by remember { mutableIntStateOf(0) }
            val latestDockedMenuEdgePx by rememberUpdatedState(dockedMenuEdgePx)
            val latestReach by rememberUpdatedState(controlsReach)
            val latestTopReach by rememberUpdatedState(controlsTopReach)
            LaunchedEffect(playerViewRef, dockedMenuEdgePx, controlsReach, controlsTopReach) {
                playerViewRef?.subtitleView?.let {
                    padSubtitlesClearOfControls(subtitleManager, it, dockedMenuEdgePx, controlsReach, controlsTopReach)
                }
            }
            // The subtitle manager resizes and moves the canvas on its own
            // (video size, aspect, letterbox), so re-pad after each layout too.
            DisposableEffect(playerViewRef) {
                val subtitleView = playerViewRef?.subtitleView ?: return@DisposableEffect onDispose { }
                val listener = android.view.View.OnLayoutChangeListener { view, _, _, _, _, _, _, _, _ ->
                    view.post {
                        padSubtitlesClearOfControls(
                            subtitleManager, subtitleView, latestDockedMenuEdgePx, latestReach, latestTopReach,
                        )
                    }
                }
                subtitleView.addOnLayoutChangeListener(listener)
                onDispose { subtitleView.removeOnLayoutChangeListener(listener) }
            }
            val letterboxExpansion by viewModel.letterboxExpansion.collectAsState()
            val explicitFullScreenGravity = videoGravity == "fill" || videoGravity == "stretch"
            // Scope films ship as a 2.39:1 image inside a 16:9 frame, and a
            // 1.90:1 title ships the same way, so a plain fit fits the encoded
            // black too. This measures that matte and reports the aspect of the
            // picture hiding inside the frame — the coded aspect itself when
            // there is nothing to discount. Off wherever the video is not what
            // is on screen, and off for the gravities the user has already
            // decided for themselves.
            val letterboxContentAspect = rememberLetterboxContentAspect(
                playerView = playerViewRef,
                enabled = letterboxExpansion != LetterboxExpansion.Off &&
                    !explicitFullScreenGravity &&
                    !isInPictureInPictureMode &&
                    !castState.isConnected,
                videoAspect = codedVideoAspect,
                mediaKey = uiState.mediaMountGeneration,
                cacheKey = letterboxMatteCacheKey(
                    // Downloads carry no server URL by design, and content and
                    // media-file ids are server-scoped, so keying them on the
                    // rest of the tuple alone would let two servers' downloads
                    // share an entry. The local URI names those stored bytes
                    // exactly, and is stable across plays of the download.
                    origin = uiState.serverUrl.ifBlank {
                        uiState.streamUrl
                            ?.takeIf { it.startsWith("file://") || it.startsWith("content://") }
                            .orEmpty()
                    },
                    contentId = uiState.contentId,
                    mediaFileId = uiState.mediaFileId,
                    codedWidth = pictureInPictureVideoWidth,
                    codedHeight = pictureInPictureVideoHeight,
                ),
            )
            // Expanding means giving the surface the shape of the PICTURE rather
            // than of the coded frame, and letting the frame overflow it. The
            // surface box below is that shape; ZOOM then scales the frame to
            // cover it, which lands the clip inside the encoded matte by
            // construction rather than by a threshold.
            val letterboxExpanding = codedVideoAspect > 0f &&
                letterboxContentAspect > codedVideoAspect
            // In tabletop mode Next Up occupies the controls pane. The video
            // keeps its current size and gravity in the upper pane.
            val fitNextUp = uiState.showUpNext && !useTabletopPlayerLayout
            val resizeMode = when {
                fitNextUp -> AspectRatioFrameLayout.RESIZE_MODE_FIT
                videoGravity == "fill" -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                videoGravity == "stretch" -> AspectRatioFrameLayout.RESIZE_MODE_FILL
                letterboxExpanding -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
            }
            val subtitleAppearance by viewModel.subtitleAppearance.collectAsState()
            val subtitleBrightness by viewModel.subtitleBrightnessState.effectiveBrightness.collectAsState()

            // Re-apply user subtitle styling whenever the PlayerView mounts or the
            // appearance flow emits a new value. The PlayerView's `subtitleView`
            // is a child added on first inflation, so the apply must happen at
            // least once after the AndroidView factory runs.
            // On narrow phones a 16:9 inline video can be under 200 dp tall. Keep the
            // user's size ladder readable while leaving room for several caption lines.
            val captionScale = if (captionPane == ChannelCaptionPane.Inline) {
                val height = playerRootBounds?.height() ?: 0
                if (height > 0) (with(density) { 320.dp.toPx() } / height).coerceIn(1f, 1.6f) else 1f
            } else 1f
            LaunchedEffect(playerViewRef, subtitleAppearance, subtitleBrightness, sessionPlayer, resizeMode, uiState.selectedSubtitleIndex, captionScale) {
                val pv = playerViewRef ?: return@LaunchedEffect
                subtitleManager.applyAppearance(pv, subtitleAppearance, subtitleBrightness, textScale = captionScale)
            }

            LaunchedEffect(viewModel, subtitleManager) {
                viewModel.liveSubtitleState.liveCueTracks().collect { subtitleManager.coveringTrack = it }
            }
            LaunchedEffect(viewModel, subtitleManager) {
                viewModel.secondarySubtitleTrack.collect { subtitleManager.secondaryTrack = it }
            }
            DisposableEffect(subtitleManager) {
                onDispose {
                    subtitleManager.coveringTrack = null
                    subtitleManager.secondaryTrack = null
                }
            }

            val activeTabletopPaneLayout = tabletopPaneLayout.takeIf {
                useTabletopPlayerLayout
            }
            val videoSurfaceModifier = if (fitNextUp && !isInPictureInPictureMode) {
                Modifier.fillMaxSize().videoPlayerViewport(nextUpVideoBounds, playerRootBounds)
            } else {
                val videoHeight = activeTabletopPaneLayout?.videoHeightPx
                // The system keeps the picture-in-picture window clear of the
                // camera, so padding there would only shrink the video.
                val insets = if (
                    letterboxExpansion == LetterboxExpansion.ClearOfCamera &&
                    !explicitFullScreenGravity &&
                    !isInPictureInPictureMode
                ) {
                    playerCameraInsets(playerRootBounds, videoHeight, letterboxContentAspect)
                } else {
                    VideoInsets()
                }
                // Give the fitted surface loose constraints inside the upper pane.
                // The controls below the hinge keep their own size and insets.
                val pane = if (videoHeight != null) {
                    Modifier.align(Alignment.TopCenter)
                        .fillMaxWidth()
                        .height(with(density) { videoHeight.toDp() })
                        .wrapContentSize()
                } else {
                    Modifier.align(Alignment.Center)
                }
                val safePane = pane.padding(
                    horizontal = with(density) { insets.horizontal.toDp() },
                    vertical = with(density) { insets.vertical.toDp() },
                )
                if (letterboxExpanding) safePane.aspectRatio(letterboxContentAspect) else safePane.fillMaxSize()
            }

            if (controller != null) {
                key(surfaceRecoveryGeneration) {
                    AndroidView(
                        factory = { ctx ->
                            PlayerView(ctx).apply {
                                useController = false
                                // The same SurfaceView spans Next Up mounts. Keep
                                // the outgoing frame visible while Media3 resets
                                // its item and decodes the successor's first frame.
                                setKeepContentOnPlayerReset(true)
                                this.resizeMode = resizeMode
                                layoutParams = FrameLayout.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                )
                                playerViewRef = this
                            }
                        },
                        update = { view ->
                            // Bind the SurfaceView directly to the real session player
                            // callbacks; re-binds automatically when the engine swaps.
                            view.player = sessionPlayer
                            view.resizeMode = resizeMode
                            subtitleManager.syncSubtitleVideoBounds(
                                view, channelControlsReachPx, besideDrawer = captionPane == ChannelCaptionPane.BesideChannels,
                            )
                        },
                        onRelease = { view ->
                            view.player = null
                            if (playerViewRef === view) playerViewRef = null
                        },
                        modifier = videoSurfaceModifier
                            .onGloballyPositioned { coordinates ->
                                val bounds = coordinates.boundsInWindow()
                                val next = Rect(
                                    bounds.left.roundToInt(),
                                    bounds.top.roundToInt(),
                                    bounds.right.roundToInt(),
                                    bounds.bottom.roundToInt(),
                                )
                                if (pictureInPictureSourceRect != next) {
                                    pictureInPictureSourceRect = next
                                }
                            },
                    )
                }
            }

            if (!isInPictureInPictureMode) {
                Box(videoSurfaceModifier) { videoBackend?.let { SubtitleFontsNotice(it, controlsReach) } }
            }

            // In tabletop posture the regular PlayerOverlay is deliberately
            // constrained to the controls pane. Keep playback/reconnection
            // feedback on the video itself instead of showing a spinner below
            // the hinge among the transport controls.
            if (channel == null && activeTabletopPaneLayout != null && spinnerVisible) {
                Box(
                    modifier = videoSurfaceModifier,
                    contentAlignment = Alignment.Center,
                ) {
                    PlayerLoadingSpinner()
                }
            }

            // Cast takeover surface — replaces the video AND the local player
            // controls while a Cast session is live. The local controls must not
            // render on top of it: their seek bar / gestures drive the paused
            // LOCAL player, which reads as broken buttons while casting. The
            // overlay carries its own back arrow (exit the player screen, cast
            // keeps running via the Cast SDK media notification) and play/pause
            // + stop controls.
            if (castState.isConnected) {
                // Profile-wide video intervals; the overlay's 30s/30s on older servers.
                val castSeekIntervals = rememberVideoSeekIntervals(GOOGLE_CAST_LEGACY_SEEK_INTERVALS)
                SiloCastOverlay(
                    castState = castState,
                    posterUrl = uiState.artworkUrl,
                    onPlayPause = { castManager.togglePlayback() },
                    onSkipBack = { castManager.skipBy(-castSeekIntervals.backSeconds.toDouble()) },
                    onSkipForward = { castManager.skipBy(castSeekIntervals.forwardSeconds.toDouble()) },
                    skipBackSeconds = castSeekIntervals.backSeconds,
                    skipForwardSeconds = castSeekIntervals.forwardSeconds,
                    onSelectSubtitle = { castManager.selectSubtitleTrack(it) },
                    onStopCasting = { castManager.disconnect() },
                    onSeek = { castManager.seekTo(it) },
                    onBack = { exitPlayer() },
                )
            }

            if (!isInPictureInPictureMode && !castState.isConnected) {
                val playerOverlayModifier = if (activeTabletopPaneLayout != null) {
                    Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .height(with(density) { activeTabletopPaneLayout.controlsHeightPx.toDp() })
                } else {
                    Modifier.fillMaxSize()
                }
                // Live TV owns the transport across the full player, guide and dock.
                if (channel == null) PlayerClockScope(viewModel) { clock ->
                    PlayerOverlay(
                        // A player that waits for its group plays as far as its viewer is concerned.
                        state = uiState.withPlaybackClock(clock).let { if (remoteEngine.held) it.copy(isPlaying = true) else it },
                        viewModel = viewModel,
                        roomSnapshot = roomSnapshot,
                        onRoomMarker = { seconds, kind -> watchParty?.requestSeek(seconds, kind) },
                        inRoom = inRoom,
                        inGroup = inGroup,
                        roomSuspended = roomSuspended,
                        roomStatus = roomStatus,
                        roomPendingSeekSeconds = roomPendingSeekSeconds,
                        roomSeekOrigin = { live -> watchParty?.relativeSeekOrigin(live) ?: live },
                        orientationLockSupported = canRotate && rotation != null,
                        isOrientationLocked = rotation?.locked == true,
                        landscape = landscape,
                        onToggleOrientationLock = {
                            if (canRotate && rotation != null) {
                                val next = rotation.toggleLock()
                                sessionRotation = next
                                if (!next.locked || landscape) viewModel.onSetOrientationLocked(next.locked)
                                viewModel.showControls()
                            }
                        },
                        onRotate = {
                            if (canRotate && rotation != null) {
                                sessionRotation = rotation.rotate(landscape)
                                viewModel.showControls()
                            }
                        },
                        touchesLocked = touchesLocked,
                        onLockTouches = { touchesLocked = true },
                        onControlsReachChanged = { top, bottom ->
                            controlsTopReach = top
                            controlsReach = bottom
                        },
                        alwaysShowControls = activeTabletopPaneLayout != null,
                        tabletopMode = activeTabletopPaneLayout != null,
                        onNextUpVideoBoundsChanged = { nextUpVideoBounds = it },
                        tabletopPaneHeight = activeTabletopPaneLayout?.let { layout ->
                            with(density) { layout.controlsHeightPx.toDp() }
                        },
                        brightnessFraction = playerBrightnessFraction,
                        onSetBrightness = { fraction ->
                            val appliedBrightness = fraction.coerceIn(0.02f, 1f)
                            playerBrightnessFraction = appliedBrightness
                            activity?.window?.let { window ->
                                val attributes = window.attributes
                                attributes.screenBrightness = appliedBrightness
                                window.attributes = attributes
                            }
                        },
                        spinnerVisible = spinnerVisible && activeTabletopPaneLayout == null,
                        // One Cast session at a time, so the rooms wait until it ends.
                        onOpenRooms = uiState.sessionId?.takeIf {
                            !inRoom && !castState.isConnected && devices.activeRooms(it).isNotEmpty()
                        }?.let { session -> { devices.openPicker(session) } },
                        castSlot = { discModifier ->
                            // No Cast in a party (D7).
                            if (!inRoom) {
                                SiloCastButton(
                                    modifier = discModifier,
                                    castManager = castManager,
                                    onStartCast = {
                                        castScope.launch {
                                            val spec = viewModel.prepareGoogleCastMedia()
                                            if (spec != null) castManager.prepareMedia(spec)
                                        }
                                    },
                                )
                            }
                        },
                        isFastForwardHoldActive = fastForwardHoldActive,
                        onBack = {
                            // In a party, Back opens the party panel over the
                            // retained player instead of leaving.
                            if (inRoom) partyPanelVisible = true else exitPlayer()
                        },
                        onPlayPause = {
                            // In a party every play/pause asks the room; the player
                            // changes when the room's command arrives.
                            val party = watchParty
                            val live = viewModel.uiState.value
                            if (party != null) {
                                requestRoomPlayPause(party, pause = !live.isPaused)
                            } else if (devices.routeGroupToggle(live.sessionId, live.isPaused) == null) {
                                viewModel.onPlayPause()
                            }
                        },
                        onSeek = { position ->
                            // Authorized seeks land only through the room's command.
                            val party = watchParty
                            if (party != null) party.requestSeek(position)
                            else if (!devices.transport(viewModel.uiState.value.sessionId, "seek", position)) viewModel.onSeek(position)
                        },
                        onSkipBy = skipBy,
                        onToggleControls = { viewModel.onToggleControls() },
                        onFastForwardHold = { active -> fastForwardHoldActive = active },
                        onSelectSubtitle = { viewModel.onSelectSubtitle(it) },
                        onSelectAudio = { viewModel.onSelectAudio(it) },
                        onSelectVersion = { viewModel.onSelectVersion(it) },
                        pictureInPictureAvailable = activity?.let {
                            pictureInPictureCoordinator.canOfferPictureInPicture(it, SiloPictureInPictureSurface.Mobile)
                        } == true,
                        onEnterPictureInPicture = {
                            activity?.let {
                                pictureInPictureCoordinator.enterPictureInPictureOnRequest(
                                    it,
                                    SiloPictureInPictureSurface.Mobile,
                                )
                            }
                        },
                        onDockedMenuEdgeChanged = { edge -> dockedMenuEdgePx = edge },
                        modifier = playerOverlayModifier,
                    )
                }
            }
        }

        // Party only: after repeated stalls, offer one step down the same
        // file's quality ladder. Hidden when no lower rung exists.
        var lowerQualityDeclined by remember { mutableStateOf(false) }
        LaunchedEffect(roomOfferLowerQuality) {
            if (!roomOfferLowerQuality) lowerQualityDeclined = false
        }
        if (roomOfferLowerQuality &&
            !lowerQualityDeclined &&
            uiState.versionSwitchMessage == null &&
            viewModel.lowerRoomQualityLabel() != null
        ) {
            Surface(
                color = Color.Black.copy(alpha = 0.85f),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
                    .padding(top = 16.dp)
                    .widthIn(max = 420.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(start = 14.dp, end = 4.dp),
                ) {
                    Text(
                        text = stringResource(CommonR.string.player_watchParty_lowerQualityPrompt),
                        color = Color.White,
                        fontSize = 13.sp,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    TextButton(enabled = !touchesLocked, onClick = {
                        lowerQualityDeclined = true
                        viewModel.lowerRoomQuality()
                    }) { Text(stringResource(CommonR.string.player_watchParty_lowerQuality)) }
                    TextButton(enabled = !touchesLocked, onClick = { lowerQualityDeclined = true }) {
                        Text(stringResource(CommonR.string.player_watchParty_lowerQualityDecline))
                    }
                }
            }
        }

        // Party only: a one-time room event (the party kept playing, or went
        // on without someone), shown briefly below the room status.
        roomEventNotice?.let { (_, text) ->
            if (!isInPictureInPictureMode) {
                Surface(
                    color = Color.Black.copy(alpha = 0.78f),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .statusBarsPadding()
                        .padding(top = 64.dp, start = 16.dp, end = 16.dp)
                        .widthIn(max = 420.dp),
                ) {
                    Text(
                        text = text,
                        color = Color.White,
                        fontSize = 13.sp,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    )
                }
            }
        }

        // Non-fatal quality/version-switch message: a dismissable pill over the
        // still-playing video, not a fatal full-screen error.
        uiState.versionSwitchMessage?.let { message ->
            Surface(
                color = Color(0xFFB45309).copy(alpha = 0.94f),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
                    .padding(top = 16.dp)
                    .widthIn(max = 360.dp)
                    .clickable(enabled = !touchesLocked) { viewModel.dismissVersionSwitchMessage() },
            ) {
                Text(
                    text = message.text(),
                    color = Color.White,
                    fontSize = 13.sp,
                    lineHeight = 17.sp,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                )
            }
        }
        // Cover the whole window, including the video pane on a folded phone.
        if (touchesLocked && !isInPictureInPictureMode) {
            PlayerTouchLock {
                touchesLocked = false
                viewModel.showControls()
            }
        }
    }

    if (watchParty != null && uiState.error == null && !partyPanelVisible) {
        WatchPartyOverlay(
            party = watchParty,
            room = roomSnapshot,
            // A new load publishes its content ID before its title. Keep the
            // previous episode's metadata off the countdown while it loads.
            title = if (!uiState.isLoading && uiState.contentId == roomSnapshot?.selectedContentId) {
                listOfNotNull(uiState.displaySubtitle().takeIf { it.isNotBlank() }, uiState.title.takeIf { it.isNotBlank() }).joinToString(" · ")
            } else null,
            playing = uiState.isPlaying,
            onGuestBack = { if (!touchesLocked) partyPanelVisible = true },
            touchesLocked = touchesLocked,
        )
    }

    // The party panel (D2) over the retained player. Dismissing it never
    // touches playback; only Leave and End take the player away.
    val party = watchParty
    if (party != null && partyPanelVisible && !touchesLocked) {
        val availability by watchPartyAvailability.availability.collectAsState()
        val serverRegistry: ServerRegistry = koinInject()
        val handoff: WatchPartyHandoff = koinInject()
        val activeServer by serverRegistry.activeEntry.collectAsState()
        val titleFinished by party.titleFinished.collectAsState()
        // Actions are not hidden while another request finishes; the room
        // owner runs them one at a time.
        val eligibility = watchPartyEligibility(
            room = roomSnapshot,
            features = (availability as? WatchPartyAvailability.Available)?.features,
            busy = false,
            personalVotesKnown = true,
        )
        WatchPartyPanelSheet(
            room = roomSnapshot,
            eligibility = eligibility,
            inviteUrl = roomSnapshot
                ?.takeIf { it.selfRole == MemberRole.Host }
                ?.let { room -> activeServer?.url?.let { watchPartyInviteUrl(it, room.invitePath) } },
            playbackEnded = titleFinished,
            onReturnToLobby = {
                partyPanelVisible = false
                roomScope.launch {
                    val result = watchTogetherRepository.stopPlayback()
                    if (result !is ApiResult.Success) {
                        Toast.makeText(
                            context,
                            watchPartyErrorText(result, uiText(CommonR.string.player_watchParty_returnToLobbyFailed)).text(context),
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
            },
            onReplaceTitle = { item, playing ->
                handoff.rememberPreview(item)
                roomScope.launch {
                    val result = watchTogetherRepository.replaceSelection(
                        SetSelectionRequest(item.contentId, item.fileId, item.libraryId),
                        playing,
                    )
                    if (result !is ApiResult.Success) {
                        Toast.makeText(
                            context,
                            watchPartyErrorText(result, uiText(CommonR.string.watchParty_error_switchTo, item.title)).text(context),
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
            },
            onEndForEveryone = {
                partyPanelVisible = false
                party.endForEveryone()
                exitPlayer()
            },
            onLeave = {
                partyPanelVisible = false
                party.leave()
                exitPlayer()
            },
            onDismiss = { partyPanelVisible = false },
        )
    }
}

/**
 * Collects a party-only flow, or holds [default] for solo playback. A nullable
 * StateFlow can't be `collectAsState`d directly, so this bridges both cases to
 * a stable [State].
 */
@Composable
private fun <T> StateFlow<T>?.collectOrDefault(default: T): State<T> {
    val solo = remember { MutableStateFlow(default) }
    return (this ?: solo).collectAsState()
}

private fun PlaybackExecutionPlan?.validatedPassthroughCodecs(): List<String> {
    val plan = this ?: return emptyList()
    return plan.source.audioCodec
        ?.takeIf { plan.claims.audio.passthrough }
        ?.let { listOf(it) }
        .orEmpty()
}

/**
 * Keep cues in the visible picture beside a docked menu and above the timeline.
 * The second subtitle also keeps below the title row, which ends at [controlsTopReach].
 * All of them are measured in root pixels.
 */
@androidx.annotation.OptIn(UnstableApi::class)
private fun padSubtitlesClearOfControls(
    manager: SubtitleManager,
    subtitleView: androidx.media3.ui.SubtitleView,
    dockedMenuEdgePx: Float?,
    controlsReach: Int,
    controlsTopReach: Int,
) {
    val location = IntArray(2)
    subtitleView.getLocationInWindow(location)
    val viewRight = location[0] + subtitleView.width
    val overlap = dockedMenuEdgePx
        ?.let { edge -> (viewRight - edge).toInt().coerceIn(0, subtitleView.width / 2) }
        ?: 0
    val belowCanvas = subtitleView.rootView.height - location[1] - subtitleView.height
    val lift = if (controlsReach == 0) 0 else (controlsReach - belowCanvas).coerceIn(0, subtitleView.height)
    val covered = (controlsTopReach - location[1]).coerceIn(0, subtitleView.height)
    manager.liftTextCues(subtitleView, lift, rightPx = overlap, topPx = covered)
}

@Composable
private fun playerCameraInsets(root: Rect?, videoHeight: Int?, aspect: Float): VideoInsets {
    // Compose tracks inset changes across rotations. The window also supplies
    // the individual rectangles, including which corner a cutout occupies.
    val cutout = WindowInsets.displayCutout
    val density = LocalDensity.current
    val direction = LocalLayoutDirection.current
    val safe = VideoInsets(
        horizontal = maxOf(cutout.getLeft(density, direction), cutout.getRight(density, direction)),
        vertical = maxOf(cutout.getTop(density), cutout.getBottom(density)),
    )
    if (root == null || aspect <= 0f || safe == VideoInsets()) return safe
    val display = ViewCompat.getRootWindowInsets(LocalView.current)?.displayCutout ?: return safe
    val bounds = display.boundingRects
    if (bounds.isEmpty()) return safe
    val pane = root.toComposeIntRect()
    val waterfall = display.waterfallInsets
    return cameraClearance(
        pane = if (videoHeight == null) pane else pane.copy(bottom = pane.top + videoHeight),
        aspect = aspect,
        cutouts = bounds.map { it.toComposeIntRect() },
        waterfall = VideoInsets(
            maxOf(waterfall.left, waterfall.right),
            maxOf(waterfall.top, waterfall.bottom),
        ),
    )
}
