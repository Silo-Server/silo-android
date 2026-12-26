@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package org.siloserver.silo.tv.ui.screens.player

import org.siloserver.silo.common.player.SubtitleMoveKeys
import org.siloserver.silo.common.remote.RemoteDevices
import org.siloserver.silo.common.remote.RemotePlayer
import org.siloserver.silo.common.remote.Bind
import org.siloserver.silo.common.remote.RemoteEngine
import org.siloserver.silo.common.remote.RemotePlayerBinding
import org.siloserver.silo.common.remote.RemoteOutput
import org.siloserver.silo.common.remote.RemoteControls
import org.siloserver.silo.common.remote.isPlayingInGroup
import org.siloserver.silo.common.remote.isCueing
import org.siloserver.silo.model.settings.SubtitlePlacement
import org.siloserver.silo.player.trackLanguageDisplayName
import org.siloserver.silo.common.player.PlaybackStatsContext
import org.siloserver.silo.common.player.watchparty.WatchPartyOverlay
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.i18n.displayUppercase
import org.siloserver.silo.common.i18n.stringResourceWithNames
import org.siloserver.silo.common.i18n.localizedResources
import org.siloserver.silo.common.ui.seasonLabel
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.playback.SubtitleSyncNotice
import android.app.Activity
import android.content.ComponentName
import android.content.res.Resources
import android.graphics.Rect
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.absolutePadding
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bedtime
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.zIndex
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.Timeline
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.google.common.util.concurrent.MoreExecutors
import kotlin.math.roundToInt
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import org.koin.compose.koinInject
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.settings.SeekIntervalStore
import org.siloserver.silo.model.settings.SeekIntervalPair
import org.koin.compose.viewmodel.koinViewModel
import org.koin.core.parameter.parametersOf
import org.siloserver.silo.cast.SiloCastControlCommand
import org.siloserver.silo.cast.SiloCastPlaybackState
import org.siloserver.silo.cast.SiloCastQualityOption
import org.siloserver.silo.common.pip.SiloPictureInPictureCoordinator
import org.siloserver.silo.common.pip.SiloPictureInPicturePlaybackState
import org.siloserver.silo.common.pip.SiloPictureInPictureSurface
import org.siloserver.silo.common.player.allowsAudioDelay
import org.siloserver.silo.common.player.streamMayTakeLocalRoute
import org.siloserver.silo.common.player.videoPlayerViewport
import org.siloserver.silo.common.player.videoViewportBounds
import org.siloserver.silo.common.player.ActivePlayerHolder
import org.siloserver.silo.common.player.VideoSeekRouter
import org.siloserver.silo.common.player.AudioCapabilityManager
import org.siloserver.silo.common.player.DisplayHdrProbe
import org.siloserver.silo.common.player.playbackDisplayId
import org.siloserver.silo.common.player.DisplayModeSwitchGuard
import org.siloserver.silo.common.player.HdrDisplayController
import org.siloserver.silo.common.player.LetterboxInsets
import org.siloserver.silo.common.player.PlaybackSpeedAudioPolicy
import org.siloserver.silo.common.player.DecodedAudioRemountEffect
import org.siloserver.silo.common.player.TrackSelectionSettle
import org.siloserver.silo.common.player.PlayWhenReadyReconciliationGate
import org.siloserver.silo.common.player.reportsOwnPlayWhenReady
import org.siloserver.silo.common.player.PlaybackCapabilityDetector
import org.siloserver.silo.common.player.PlaybackPreflightListener
import org.siloserver.silo.common.player.PlayerErrorMountAttribution
import org.siloserver.silo.common.player.playerErrorMountAttribution
import org.siloserver.silo.common.player.NoticeTone
import org.siloserver.silo.common.player.EarlyEndReason
import org.siloserver.silo.common.player.PlayerNotice
import org.siloserver.silo.common.player.menuLabel
import org.siloserver.silo.common.player.playerNotice
import org.siloserver.silo.common.player.subtitle.liveCueTracks
import org.siloserver.silo.common.player.video.ManualMarkerKind
import org.siloserver.silo.common.player.SessionState
import org.siloserver.silo.common.player.rememberPlayerSpinnerVisible
import org.siloserver.silo.common.player.SiloPlaybackService
import org.siloserver.silo.common.player.stopSessionPlayerOnScreenExit
import org.siloserver.silo.common.player.SleepTimerState
import org.siloserver.silo.common.player.SubtitleFontsNotice
import org.siloserver.silo.common.player.SubtitleManager
import org.siloserver.silo.common.player.VideoPlayerMediaSpec
import org.siloserver.silo.common.player.plannedProgressiveBitrateBps
import org.siloserver.silo.common.player.subtitlesForVideoMediaMount
import org.siloserver.silo.common.player.mediaMountKey
import org.siloserver.silo.common.player.mountedPlaybackKey
import org.siloserver.silo.common.player.updatedVideoDecoderCounters
import org.siloserver.silo.common.player.renderedVideoFrames
import org.siloserver.silo.common.player.VideoPlaybackAnalyticsListener
import org.siloserver.silo.common.player.videoMountToken
import org.siloserver.silo.common.player.backend.VideoPlaybackBackend
import org.siloserver.silo.common.player.backend.VideoPlaybackBackendFactory
import org.siloserver.silo.common.player.validatedColorRangeFallback
import org.siloserver.silo.common.player.video.PlaybackRuntimeCorrectionMetrics
import org.siloserver.silo.common.player.video.PlaybackStartupStallDetector
import org.siloserver.silo.common.player.video.PostResumeVideoStallDetector
import org.siloserver.silo.common.player.video.VideoPlayerTrackEntry
import org.siloserver.silo.common.ui.components.ThumbhashImage
import org.siloserver.silo.playback.subtitleLabelIndicatesHearingImpaired
import org.siloserver.silo.domain.player.BufferingQualityNotice
import org.siloserver.silo.domain.player.BufferingQualityPill
import org.siloserver.silo.domain.player.IntroAutoSkipState
import org.siloserver.silo.model.playback.PlaybackExecutionPlan
import org.siloserver.silo.model.playback.SubtitleIdentity
import org.siloserver.silo.model.playback.executableMedia3ClientTransformations
import org.siloserver.silo.model.playback.activeOriginalHttpClaims
import org.siloserver.silo.model.settings.SubtitleAppearance
import org.siloserver.silo.model.settings.SubtitlePositionPreset
import org.siloserver.silo.model.watchtogether.RoomSnapshot
import org.siloserver.silo.watchtogether.RoomTransportIntent
import org.siloserver.silo.watchtogether.roomTransportAuthorized
import org.siloserver.silo.player.formatSubtitleTrackDisplayLabel
import org.siloserver.silo.tv.R
import org.siloserver.silo.tv.cast.SiloCastVolumeState
import org.siloserver.silo.tv.cast.TvSiloCastPlayerAdapter
import org.siloserver.silo.tv.cast.TvSiloCastReceiver
import org.siloserver.silo.tv.data.preferences.PlaybackQuality
import org.siloserver.silo.tv.ui.screens.cast.TvRemotePlaybackTransition
import org.siloserver.silo.tv.ui.components.TvMediaCard
import org.siloserver.silo.tv.ui.focus.TvContentInitialFocusMaxAttempts
import org.siloserver.silo.tv.ui.focus.TvFocusLog
import org.siloserver.silo.tv.ui.focus.claimFocusOrReport
import org.siloserver.silo.tv.ui.focus.requestFocusUntilObserved
import org.siloserver.silo.tv.ui.theme.TvSmoothBringIntoViewSpec
import org.siloserver.silo.tv.ui.components.bidiIsolated
import org.siloserver.silo.tv.ui.theme.LeftToRight
import org.siloserver.silo.common.i18n.isRightToLeftText
import org.siloserver.silo.common.i18n.currentNumberLocale
import org.siloserver.silo.model.catalog.EpisodeLabel
import org.siloserver.silo.model.catalog.EpisodeCodeStyle
import org.siloserver.silo.common.i18n.text

private const val CONTROLS_AUTO_HIDE_MS = 5_000L
// Pre-revision-9 relative seeks: 10s back, 30s forward, matching tvOS
// (gobackward.10 / goforward.30). A server with the profile-wide
// player.video_skip_* settings replaces them (see resolvedSkip*Ms below).
internal val LEGACY_TV_VIDEO_SEEK_INTERVALS = SeekIntervalPair(backSeconds = 10, forwardSeconds = 30)
// How long the transient skip indicator stays up after the last D-pad skip.
private const val SKIP_FEEDBACK_HIDE_MS = 1_200L
private const val CLEAN_SEEK_HOLD_THRESHOLD_MS = 300L
private const val CLEAN_QUICK_SKIP_CAPTURE_MS = 200L
/** How long after a pill answered Back in the key bridge the BackHandler still treats it as that press. */
private const val PILL_BACK_PRESS_WINDOW_MS = 1_000L
/** The same, for a press the bridge has not yet seen released: a long hold, bounded. */
private const val PILL_BACK_PRESS_HELD_MS = 10_000L

private sealed interface TvIdleOverlayFocusTarget {
    data object Scrubber : TvIdleOverlayFocusTarget

    /** The play/pause button. */
    data object Transport : TvIdleOverlayFocusTarget

    /** A named transport control, such as the menu button a closing menu returns to. */
    data class Button(val target: TvTransportTarget) : TvIdleOverlayFocusTarget
}

private data class TvIdleOverlayFocusRequest(
    val target: TvIdleOverlayFocusTarget = TvIdleOverlayFocusTarget.Transport,
    val nonce: Int = 0,
)

/**
 * Manual rate step for a hidden-controls hold-seek. Delegates to
 * [TvSeekRateLadder] so this control and the focused scrubber walk the same
 * ladder as the Apple clients.
 */
internal fun adjustedCleanPlaybackSeekRate(currentRate: Int, adjustment: Int): Int {
    if (adjustment == 0) return currentRate
    return TvSeekRateLadder.bumped(currentRate, adjustment)
}

internal fun shouldEnterCleanPlaybackSeekHold(
    allowsHold: Boolean,
    pressDurationMs: Long,
): Boolean = allowsHold && pressDurationMs >= CLEAN_SEEK_HOLD_THRESHOLD_MS

internal fun isCleanPlaybackSeekAdjustmentTap(
    repeated: Boolean,
    pressDurationMs: Long,
): Boolean = !repeated && pressDurationMs < CLEAN_SEEK_HOLD_THRESHOLD_MS

/**
 * One hold-seek tick for the hidden-controls scan. Advances by the ladder's
 * content-per-elapsed-time so the speed matches tvOS `beginHoldSeek`.
 */
internal fun advanceCleanPlaybackSeekPreview(
    previewSec: Double,
    durationSec: Double,
    rate: Int,
    elapsedMillis: Long = TvSeekRateLadder.TICK_MILLIS,
): Double {
    val safePreview = previewSec.takeIf { it.isFinite() }?.coerceAtLeast(0.0) ?: 0.0
    val next = (safePreview + TvSeekRateLadder.elapsedSeconds(rate, elapsedMillis)).coerceAtLeast(0.0)
    return if (durationSec.isFinite() && durationSec > 0.0) {
        next.coerceAtMost(durationSec)
    } else {
        next
    }
}

/** The remote key, HUD and Cast must all toggle the same playback intent. */
private fun TvPlayerViewModel.togglePlayback(devices: RemoteDevices, watchParty: TvWatchPartyScreenController?): Boolean {
    if (watchParty != null) return watchParty.togglePlayPause()
    val live = uiState.value
    devices.routeGroupToggle(live.sessionId, live.isPaused)?.let { return it }
    onPlayPause()
    return true
}

/**
 * Full-screen TV player. The ExoPlayer itself lives in [SiloPlaybackService];
 * we drive it via a [MediaController]. The Compose overlay ([TvPlayerControls])
 * replaces the default [PlayerView] controller so we own focus, skip buttons,
 * and the subtitle / audio menus.
 */
@Composable
fun TvPlayerScreen(
    remotePlayback: org.siloserver.silo.network.apiv2.RemoteStart? = null,
    contentId: String,
    libraryId: Int? = null,
    onExit: () -> Unit,
    // Watch Party host Stop: the room is back in its lobby and this device is
    // still a member. Receives the room id.
    onReturnToWatchPartyLobby: (String) -> Unit,
    // The Watch Party ended under this player (or its membership is gone);
    // the hub explains why and offers Rejoin.
    onWatchPartyEnded: () -> Unit = onExit,
    // Up Next On Deck pick: replace this player with one for that item.
    onPlayOnDeckItem: (contentId: String, itemType: String) -> Unit = { _, _ -> },
    preferredFileId: Int? = null,
    // The viewer picked preferredFileId's version: the start pins it.
    versionChosen: Boolean = false,
    preferredQuality: String? = null,
    // Watch Party room. When non-null, [WatchPartyPlayback] binds this player
    // to the room for the lifetime of the screen and the room's playback
    // context, not the route's content, decides what plays.
    roomId: String? = null,
    resumePositionOverride: Double? = null,
    // Pre-playback track selections chosen on the detail screen (null = auto;
    // subtitle -1 = Off). Audio goes to the server session start; subtitle is
    // applied client-side once the player's tracks land.
    initialAudioTrackIndex: Int? = null,
    initialAudioPickedThisSession: Boolean = false,
    initialSubtitleTrackIndex: Int? = null,
    // True when the carried subtitle index is the detail row's Auto preview
    // rather than the viewer's own pick (it still decides what starts).
    initialSubtitleAutoResolved: Boolean = false,
    // Consecutive auto-advance count (pass-out protection); 0 = manual start.
    autoAdvanceCount: Int = 0,
    episodeSelectionHandoff: org.siloserver.silo.common.player.video.EpisodeSelectionHandoff? = null,
    // False while Navigation fades this screen in or out. True Black Bars
    // keeps the black plate meanwhile (see `clearBars`).
    navigationSettled: Boolean = true,
    // The running shuffle this item is a pick of; picks play from the beginning.
    shuffleId: String? = null,
    // The phone launch that opened this player, checked when it registers.
    castLaunchId: String? = null,
    // Called when that launch went stale before this player registered. It
    // runs stopPlayback and leaves only while this player is still on top.
    onStaleCastLaunch: (stopPlayback: () -> Unit) -> Unit = { stopPlayback ->
        stopPlayback()
        onExit()
    },
    // Scope the ViewModel key by fileId too so switching 4K <-> 1080p on
    // the detail screen and replaying actually spins up a fresh player
    // session instead of reusing the cached one bound to the first fileId.
    viewModel: TvPlayerViewModel = koinViewModel(
        key = "tv-player-$contentId-$libraryId-${preferredFileId ?: "auto"}${if (versionChosen) "-chosen" else ""}-${preferredQuality ?: "quality-auto"}-${roomId ?: "solo"}-${resumePositionOverride ?: "server"}-${initialAudioTrackIndex ?: "a"}-${initialSubtitleTrackIndex ?: "s"}-${shuffleId ?: "in-order"}",
        parameters = {
            parametersOf(
                TvPlayerLaunchArgs(
                    remotePlayback = remotePlayback,
                    libraryId = libraryId,
                    contentId = contentId,
                    preferredFileId = preferredFileId,
                    versionChosen = versionChosen,
                    preferredQuality = preferredQuality,
                    roomId = roomId,
                    resumePositionOverride = resumePositionOverride,
                    initialAudioTrackIndex = initialAudioTrackIndex,
                    initialAudioPickedThisSession = initialAudioPickedThisSession,
                    initialSubtitleTrackIndex = initialSubtitleTrackIndex,
                    initialSubtitleAutoResolved = initialSubtitleAutoResolved,
                    autoAdvanceCount = remotePlayback?.autoAdvances ?: autoAdvanceCount,
                    episodeSelectionHandoff = episodeSelectionHandoff,
                    shuffleId = shuffleId,
                ),
            )
        },
    ),
    backendFactory: VideoPlaybackBackendFactory = koinInject(),
    subtitleManager: SubtitleManager = koinInject(),
    audioCapabilityManager: AudioCapabilityManager = koinInject(),
    capabilityDetector: PlaybackCapabilityDetector = koinInject(),
    activePlayerHolder: ActivePlayerHolder = koinInject(),
    pictureInPictureCoordinator: SiloPictureInPictureCoordinator = koinInject(),
    siloCastReceiver: TvSiloCastReceiver = koinInject(),
    seekIntervalStore: SeekIntervalStore = koinInject(),
) {
    // Profile-wide video intervals. Key handlers read the store at press time
    // (they are installed once), so a settings change applies to the next
    // skip without restarting playback; the displayed glyphs recompose.
    val seekIntervalState by seekIntervalStore.state.collectAsState()
    val seekIntervals = seekIntervalState.video(LEGACY_TV_VIDEO_SEEK_INTERVALS)
    fun resolvedSkipBackMs(): Long = seekIntervalStore.state.value.video(LEGACY_TV_VIDEO_SEEK_INTERVALS).backMs
    fun resolvedSkipForwardMs(): Long =
        seekIntervalStore.state.value.video(LEGACY_TV_VIDEO_SEEK_INTERVALS).forwardMs
    // Player open is a refresh edge (Android has no settings realtime consumer).
    LaunchedEffect(seekIntervalStore) { seekIntervalStore.refresh() }
    // The player never takes text input, so any soft keyboard visible here
    // leaked in from a prior screen (e.g. starting playback from a search with
    // the IME up). Dismiss it on entry — belt-and-braces over the source fixes
    // in TvSearchScreen / TvTextInputDialog.
    val keyboardController = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    LaunchedEffect(Unit) { runCatching { keyboardController?.hide() } }
    val state by viewModel.presentationState.collectAsState()
    val trickplayThumbnail by viewModel.trickplayThumbnail.collectAsState()
    val isInPictureInPictureMode by pictureInPictureCoordinator.isInPictureInPictureMode.collectAsState()
    // PlayerView surface must bind to THIS, not the MediaController, so the
    // swap. Mirrors phone PlayerScreen. The MediaController is kept for transport.
    val sessionPlayer by activePlayerHolder.player.collectAsState()
    val notice by viewModel.notice.collectAsState()
    val hudSubtitleSync by viewModel.hudSubtitleSync.collectAsState()
    val liveSubtitles by viewModel.liveSubtitleSummary.collectAsState()
    val secondarySubtitles by viewModel.secondarySubtitleState.collectAsState()
    val remoteMessage by viewModel.remoteMessage.collectAsState()
    LaunchedEffect(remoteMessage?.id) {
        remoteMessage?.let { message ->
            kotlinx.coroutines.delay(message.durationMs)
            viewModel.clearRemoteMessage()
        }
    }
    val sessionState by viewModel.sessionState.collectAsState()
    val introSkipState by viewModel.introSkipState.collectAsState()
    val activeMarkerSkipTarget by viewModel.manualMarkerSkipTarget.collectAsState()
    val introSkipCountdownRun by viewModel.introSkipCountdownRun.collectAsState()
    val introSkipTimerRunning by viewModel.introSkipTimerRunning.collectAsState()
    val segmentSkipState by viewModel.segmentSkipState.collectAsState()
    val segmentSkipCountdownRun by viewModel.segmentSkipCountdownRun.collectAsState()
    val segmentSkipTimerRunning by viewModel.segmentSkipTimerRunning.collectAsState()
    val bufferingPill by viewModel.bufferingPill.collectAsState()
    val bufferingCountdownRun by viewModel.bufferingCountdownRun.collectAsState()
    val bufferingTimerRunning by viewModel.bufferingTimerRunning.collectAsState()
    val bufferingNoticeKind by viewModel.bufferingNotice.collectAsState()
    val bufferingAutoLimited by viewModel.bufferingAutoLimited.collectAsState()
    // The buffering pill's focused action, if any: root Select acts on it.
    var bufferingPillFocusedAction by remember { mutableStateOf<TvBufferingPillAction?>(null) }
    val savedAppearance by viewModel.subtitleAppearance.collectAsState()
    val subtitlePlacement by viewModel.subtitlePosition.placement.collectAsState()
    val subtitlesCanMove by viewModel.subtitlePosition.supported.collectAsState()
    val subtitleAppearance = savedAppearance.withPlacement(subtitlePlacement)
    val subtitleBrightness by viewModel.subtitleBrightnessState.effectiveBrightness.collectAsState()
    val subtitleTextOpacitySupported by viewModel.subtitleTextOpacitySupported.collectAsState()
    val brightnessState = viewModel.subtitleBrightnessState
    val storedSubtitleBrightness by brightnessState.brightness.collectAsState()
    val subtitleBrightnessSupported by brightnessState.supported.collectAsState()
    val subtitleBrightnessDeviceOverride by brightnessState.deviceOverride.collectAsState()
    val subtitleBrightnessRange by brightnessState.activeDynamicRange.collectAsState()
    val subtitlesMatchDevice by brightnessState.matchesDevice.collectAsState()
    val devices: RemoteDevices = koinInject()
    val inGroup = devices.isPlayingInGroup(state.sessionId)
    val savedPlaybackSpeed by viewModel.playbackSpeed.collectAsState()
    val playbackSpeed = if (inGroup) 1.0 else savedPlaybackSpeed
    val sleepTimerState by viewModel.sleepTimerState.collectAsState()
    val introSkipMode by viewModel.introSkipMode.collectAsState()
    val autoPlayNextEnabled by viewModel.autoPlayNextEnabled.collectAsState()
    val audioDelayMs by viewModel.audioDelayMs.collectAsState()
    val audioOutputPath by viewModel.audioOutputPath.collectAsState()
    val subtitleDelayMs by viewModel.subtitleDelayMs.collectAsState()
    val hdrEnabled by viewModel.hdrEnabled.collectAsState()
    val dolbyVisionEnabled by viewModel.dolbyVisionEnabled.collectAsState()
    val forceHdrPassthrough by viewModel.forceHdrPassthrough.collectAsState()
    val trueBlackBars by viewModel.trueBlackBars.collectAsState()
    val dolbyVisionSwitchInFlight by viewModel.dolbyVisionSwitchInFlight.collectAsState()
    val subtitleSearch by viewModel.subtitleSearch.collectAsState()
    val aiTranslate by viewModel.aiTranslate.collectAsState()
    val lifecycleOwner = LocalLifecycleOwner.current
    val latestOnExit by rememberUpdatedState(onExit)
    val context = LocalContext.current
    val strings = LocalResources.current
    val hdrDisplayController = remember { HdrDisplayController() }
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
    val displayHdrProbe = remember(outputRouteGeneration, currentPlaybackDisplayId, forceHdrPassthrough) {
        DisplayHdrProbe.probeDetailed(
            context, currentPlaybackDisplayId, forcePassthrough = forceHdrPassthrough,
        )
    }
    val displayHdr = displayHdrProbe.hdr
    LaunchedEffect(displayHdrProbe) {
        viewModel.subtitleBrightnessState.onDisplayHdrProbe(displayHdrProbe)
    }
    val audioCaps by audioCapabilityManager.capabilities.collectAsState()
    val rootFocus = remember { FocusRequester() }
    var playerRootHasFocus by remember { mutableStateOf(false) }
    // While an error shows, its first button holds the focus the root
    // otherwise does (see tvPlayerRootFocusTarget).
    val errorFocus = remember { FocusRequester() }
    var errorHasFocus by remember { mutableStateOf(false) }
    val showingError = state.error != null
    var exitRequested by remember { mutableStateOf(false) }
    // The open player menu and what Playback shows in its place. Kept while
    // the HUD is closed, so focus can return to the menu's button.
    var hudMenu by remember { mutableStateOf(TvPlayerMenu.Info) }
    var playbackDetail by remember { mutableStateOf<TvPlaybackDetail?>(null) }
    // Whether a transport button has focus; Down there has nothing below it.
    var transportRowHasFocus by remember { mutableStateOf(false) }
    var subtitleFocusedStableId by remember { mutableStateOf<String?>(null) }
    // Captured PlayerView reference so subtitleManager.applyAppearance can hit
    // the inflated subtitleView after the AndroidView factory runs. Mirrors
    // the phone PlayerScreen's `playerViewRef` pattern.
    var playerViewRef by remember { mutableStateOf<PlayerView?>(null) }
    var surfaceRecoveryGeneration by remember { mutableIntStateOf(0) }
    // Latched on the first rendered frame and kept for this screen's life, so
    // remounts (subtitle changes, recovery) don't repaint the bars.
    var pictureShown by remember { mutableStateOf(false) }
    var idleOverlayFocusRequest by remember { mutableStateOf(TvIdleOverlayFocusRequest()) }
    val cleanPlaybackSeekScope = rememberCoroutineScope()
    var pendingCleanSeekDirection by remember { mutableStateOf(0) }
    var pendingCleanSeekGeneration by remember { mutableStateOf(0L) }
    var pendingCleanSeekBecameHold by remember { mutableStateOf(false) }
    var pendingCleanSeekAllowsHold by remember { mutableStateOf(false) }
    var cleanSeekHoldJob by remember { mutableStateOf<Job?>(null) }
    var cleanSeekTickJob by remember { mutableStateOf<Job?>(null) }
    var cleanSeekRampJob by remember { mutableStateOf<Job?>(null) }
    var cleanSeekRate by remember { mutableStateOf(0) }
    var cleanSeekPreviewSec by remember { mutableStateOf(0.0) }
    // The hidden-controls hold seek asks for the server's preview of where
    // it is landing; the focused scrubber's comes from the view model.
    LaunchedEffect(viewModel) {
        snapshotFlow { cleanSeekPreviewSec.takeIf { cleanSeekRate != 0 } }
            .distinctUntilChanged()
            .drop(1)
            .collect(viewModel::showTrickplay)
    }
    var cleanSeekAdjustmentDirection by remember { mutableStateOf(0) }
    var cleanSeekAdjustmentRepeated by remember { mutableStateOf(false) }
    var quickSkipCaptureGeneration by remember { mutableStateOf(0L) }
    var quickSkipCaptureActive by remember { mutableStateOf(false) }
    var quickSkipCaptureJob by remember { mutableStateOf<Job?>(null) }
    // Hidden-controls D-pad skip feedback: a transient chip + progress line so
    // the seek isn't invisible. Kept OUTSIDE showControls on purpose — showing
    // the transport would flip Left/Right from discrete skips into scrubber
    // nudges mid-sequence (dpadHorizontalSeek gates on !showControls).
    var skipSeekFeedback by remember { mutableStateOf<SkipSeekFeedback?>(null) }
    LaunchedEffect(skipSeekFeedback?.nonce) {
        if (skipSeekFeedback != null) {
            kotlinx.coroutines.delay(SKIP_FEEDBACK_HIDE_MS)
            skipSeekFeedback = null
        }
    }
    val startupStallDetector = remember { PlaybackStartupStallDetector() }
    val postResumeStallDetector = remember { PostResumeVideoStallDetector() }
    var dvSanitizerReported by remember { mutableStateOf(false) }
    var pictureInPictureVideoWidth by remember { mutableStateOf(16) }
    var pictureInPictureVideoHeight by remember { mutableStateOf(9) }
    var nextUpVideoBounds by remember { mutableStateOf<Rect?>(null) }
    var playerRootBounds by remember { mutableStateOf<Rect?>(null) }
    var pictureInPictureSourceRect by remember { mutableStateOf<Rect?>(null) }

    // Watch Party binding. Built once per roomId; null for solo playback.
    // The process RoomSession owns the room socket; this screen owns only its
    // playback binding, and disposing it never leaves the room.
    val watchParty = rememberTvWatchParty(roomId, viewModel)
    // This member's unanswered room seek: skips build on it and the timeline holds on it.
    val roomPendingSeekSeconds by remember(watchParty) {
        watchParty?.playback?.pendingSeekSeconds ?: kotlinx.coroutines.flow.MutableStateFlow<Double?>(null)
    }.collectAsState()
    val roomSnapshot: RoomSnapshot? = watchParty?.playback?.room?.collectAsState()?.value
    // Back in a party opens the party panel over the retained player.
    var showPartyPanel by remember { mutableStateOf(false) }

    // Per-session playback control socket (admin remote control). Bound for the
    // lifetime of a sessionId; reconnects on its own and never interrupts
    // playback. Separate from the Watch Party room socket above.
    val playbackRealtimeClient: org.siloserver.silo.network.PlaybackRealtimeClient = koinInject()
    LaunchedEffect(state.sessionId) {
        val id = state.sessionId ?: return@LaunchedEffect
        TvPlaybackRealtimeController(
            sessionId = id,
            client = playbackRealtimeClient,
            viewModel = viewModel,
            scope = this, // cancelled when sessionId changes / screen leaves
            // Admin transport follows the room; Stop ends only this device's
            // engagement (the exit follows through remoteStopRequests).
            roomTransport = watchParty?.let { party ->
                { action -> party.onRemoteTransport(action, exit = viewModel::remoteStop) }
            },
        ).start()
    }

    // Connect a MediaController to the SiloPlaybackService. Async —
    // downstream effects gate on a non-null controller.
    var mediaController by remember { mutableStateOf<MediaController?>(null) }
    var mountedTransportNonce by remember { mutableStateOf<Long?>(null) }
    // The backend may start collecting seeks before its controller connects.
    // Both must see the same issued targets throughout this player's lifetime.
    val issuedSeeks = remember {
        org.siloserver.silo.common.player.watchparty.IssuedSeekTracker()
    }
    val playWhenReadyReconciliationGate = remember(mediaController, roomId) {
        PlayWhenReadyReconciliationGate()
    }
    val backendPlayer = sessionPlayer
    val videoBackend = remember(backendPlayer, backendFactory) {
        backendPlayer?.let { player ->
            backendFactory.create(
                player = player,
            )
        }
    }
    // False until presets have been applied once for the current backend, so
    // only later capability changes wait for the route to settle.
    var trackPresetsApplied by remember(videoBackend) { mutableStateOf(false) }
    var presetsDecodedAudioForSpeed by remember(videoBackend) { mutableStateOf(false) }
    val presetsSettle = remember(videoBackend) { TrackSelectionSettle(TrackSelectionSettleMs) }
    LaunchedEffect(videoBackend) {
        videoBackend?.let { backend ->
            viewModel.onBackendCapabilities(backend.capabilities)
        }
    }
    // The stats' Connection path row follows each mount and the Local route.
    LaunchedEffect(videoBackend) {
        videoBackend?.connectionPath?.collect(viewModel::onConnectionPath)
    }
    // The decoder's output range, for subtitle brightness. A reading from a
    // mount other than the backend's current one counts as unknown. It is
    // keyed by the nonce actually mounted: between a new plan and its mount,
    // the outgoing decoder still reports, and the live nonce already names
    // the next item. The view model keeps that nonce, so a screen recreated
    // around the retained player keys readings the same way.
    LaunchedEffect(videoBackend) {
        val backend = videoBackend ?: return@LaunchedEffect
        backend.decodedDynamicRange.collect { sample ->
            viewModel.subtitleBrightnessState.onDecodedDynamicRange(
                sample.rangeFor(backend.activeMountInstanceId),
                viewModel.mountedTransportNonce.value,
            )
        }
    }

    // A plan that promised the Dolby Vision Profile 8 base-layer route is
    // only valid while an ordinary HEVC decoder is reading the stream. The
    // renderer reports the decoder it actually opened; anything else becomes
    // a typed replan rather than an unverified presentation.
    LaunchedEffect(videoBackend) {
        val backend = videoBackend ?: return@LaunchedEffect
        backend.baseLayerDecoderMismatch.collect { mismatch ->
            if (mismatch == null) return@collect
            val activeMountId = backend.activeMountInstanceId ?: return@collect
            if (mismatch.mountInstanceId != activeMountId) return@collect
            val mountNonce = mountedTransportNonce ?: return@collect
            if (mismatch.mountToken != null && mismatch.mountToken != mountNonce) return@collect
            val live = viewModel.uiState.value
            if (live.transportMountNonce != mountNonce) return@collect
            val plan = live.playbackPlan
            viewModel.onUnsupportedPlayback(
                org.siloserver.silo.common.player.Playability.DvBaseLayerDecoderUnavailable(
                    decoderName = mismatch.decoderName,
                    baseRange = plan?.source?.hdrFormat.orEmpty(),
                ),
                mountNonce,
            )
        }
    }
    var staleCastLaunch by remember(castLaunchId) { mutableStateOf(false) }
    val remoteStart = remember(siloCastReceiver, castLaunchId) {
        siloCastReceiver.preparingForLaunch(castLaunchId) ?: remotePlayback?.let {
            TvSiloCastReceiver.StandbyState.Preparing(title = null, controllerName = it.sourceName)
        }
    }
    val remoteActions = remember(viewModel, contentId) { TvRemoteActions() }
    TvSiloCastPlayerRegistration(
        actions = remoteActions,
        siloCastReceiver = siloCastReceiver,
        viewModel = viewModel,
        contentId = contentId,
        castLaunchId = castLaunchId,
        onStaleCastLaunch = { staleCastLaunch = true },
        watchParty = watchParty,
        mediaController = mediaController,
        playbackSpeed = playbackSpeed,
        subtitleDelayMs = subtitleDelayMs,
        hdrEnabled = hdrEnabled,
        subtitleAppearance = subtitleAppearance,
    )
    /**
     * The one terminal exit. It leaves the Watch Party when [leaveRoom]
     * (explicit host-close paths depart first; leaving is idempotent). Host
     * Stop and an ended party exit without leaving: the first keeps the
     * membership for the lobby, the second has nothing left to leave.
     *
     * Lambdas rather than local functions: every caller captures one value
     * instead of the exit's dependencies, which keeps this composable's
     * method within ART's JIT limit.
     */
    val exitPlayer: (Boolean, (() -> Unit)?) -> Unit = { leaveRoom, destination ->
        if (!exitRequested) {
            exitRequested = true
            if (leaveRoom) watchParty?.leave()
            mediaController?.let { controller ->
                // The player's own clock: the MediaController reports the title's time.
                val stream = activePlayerHolder.player.value
                viewModel.stopSessionForExitAsync(
                    positionMs = stream?.currentPosition ?: 0L,
                    durationMs = stream?.duration?.coerceAtLeast(0L) ?: 0L,
                )
                controller.pause()
                controller.stop()
                controller.clearMediaItems()
            } ?: viewModel.stopSessionForExitAsync()
            (destination ?: latestOnExit)()
        }
    }
    val stopPlaybackAndExit = { exitPlayer(true, null) }
    val remoteEngine = remember(viewModel) {
        RemoteEngine(
            paused = { viewModel.uiState.value.isPaused },
            grouped = { devices.state.value.isGroupedOn(viewModel.uiState.value.contentId) },
            sourcePosition = viewModel::roomSourcePositionForPlayer,
        )
    }
    remoteEngine.Bind(videoBackend?.player, playWhenReadyReconciliationGate)
    val remoteOwner = remember(viewModel) {
        RemotePlayer(
            position = remoteEngine::position,
            ready = remoteEngine::ready,
            ended = remoteEngine::ended,
            interrupted = remoteEngine::interrupted,
            start = remoteEngine::start,
            regain = remoteEngine::regain,
            hold = remoteEngine::hold,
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
            displaySettles = DisplayModeSwitchGuard::isSettling,
        )
    }
    RemotePlayerBinding(devices, viewModel.uiState, remoteOwner) { sample ->
        RemoteOutput(
            sample.contentId, sample.selectedFileId ?: sample.mediaFileId, sample.sessionId,
            sample.position, sample.duration, sample.isPaused,
            viewModel.currentAudioTrackIndex(sample), viewModel.selectedSubtitleTrackIndex(sample),
            !sample.isLoading && !sample.awaitingFirstFrame, sample.error != null, remotePlayback?.attempt,
            eligible = watchParty == null && sample.shuffle == null,
            buffering = sample.isBuffering,
            advancing = sample.isNextUpTransitioning && sample.error == null,
        )
    }
    // The viewer chose to leave with the TV's own remote: a phone controlling
    // the TV lets go first, so the screen they return to is not covered by
    // the "Ready for <phone>" standby. A phone's Stop exits without this, and
    // a Back during that exit's fade must not drop the phone either.
    val leavePlayerOnTv = {
        if (!exitRequested) siloCastReceiver.returnControlToTv()
        stopPlaybackAndExit()
    }
    val latestOnPlayOnDeckItem by rememberUpdatedState(onPlayOnDeckItem)
    val latestOnStaleCastLaunch by rememberUpdatedState(onStaleCastLaunch)
    // The phone's launch went stale just before this player registered. The
    // callback checks this player is still on top right before stopping what
    // it started, so a newer launch's player is never stopped or popped.
    LaunchedEffect(staleCastLaunch) {
        if (staleCastLaunch) latestOnStaleCastLaunch { exitPlayer(false) {} }
    }
    // A remote "stop"/"terminate" command tears the screen down like a Back press.
    // An administrator's stop, or the server's end of a session paused too
    // long, also says why, once: a 410 for the same stop arriving after the
    // command finds the exit already under way.
    LaunchedEffect(Unit) {
        viewModel.remoteStopRequests.collect { notice ->
            if (notice != null && !exitRequested) {
                Toast.makeText(context, notice.text(context), Toast.LENGTH_LONG).show()
            }
            stopPlaybackAndExit()
        }
    }
    LaunchedEffect(Unit) {
        viewModel.closeOnPlaybackEnd.collect {
            if (!exitRequested) stopPlaybackAndExit()
        }
    }
    val latestOnReturnToWatchPartyLobby by rememberUpdatedState(onReturnToWatchPartyLobby)
    val latestOnWatchPartyEnded by rememberUpdatedState(onWatchPartyEnded)
    if (watchParty != null && roomId != null) {
        TvWatchPartyEffects(
            watchParty = watchParty,
            roomId = roomId,
            viewModel = viewModel,
            player = mediaController,
            onReturnToLobby = { exitPlayer(false) { latestOnReturnToWatchPartyLobby(roomId) } },
            onPartyEnded = { exitPlayer(false) { latestOnWatchPartyEnded() } },
        )
    }
    // Members who may not seek get no intro pill: its only action is a seek.
    val canSeekInRoom = watchParty == null || roomTransportAuthorized(roomSnapshot, RoomTransportIntent.Seek)
    val canPlayPauseInRoom = watchParty == null ||
        roomTransportAuthorized(roomSnapshot, RoomTransportIntent.PlayPause)
    val visibleIntroSkipState = if (canSeekInRoom) introSkipState else IntroAutoSkipState.Hidden
    val latestIntroSkipState by rememberUpdatedState(visibleIntroSkipState)
    // After repeated stalls in a room: a one-line offer to step down the same
    // file's quality ladder, taken with OK while the transport is hidden.
    val qualityOffer = remember { TvWatchPartyQualityOfferState() }
    val lowerQuality = tvWatchPartyLowerQuality(
        watchParty = watchParty,
        offerState = qualityOffer,
        videoQualities = state.videoQualities,
        selectedFileResolution = state.selectedFileResolution,
    )
    val latestLowerQuality by rememberUpdatedState(lowerQuality)

    val qualityOfferVisible = lowerQuality != null &&
        !state.showControls && !state.hudOpen && !state.showNextUp
    val manualSkipTarget = tvManualMarkerSkipTarget(
        activeMarkerSkipTarget, canSeekInRoom, visibleIntroSkipState.isVisible,
        state.isLoading || state.error != null, qualityOfferVisible,
    )
    // The recap and credits pill as displayed: behind the gates above, which
    // also name its label.
    val visibleSegmentSkipState = if (manualSkipTarget != null) segmentSkipState else IntroAutoSkipState.Hidden
    // The lower-quality offer hides the pill; its timer freezes meanwhile, so
    // the pill shows with the time it had once the offer goes.
    DisposableEffect(viewModel, qualityOfferVisible) {
        viewModel.onSegmentPillCoveredChanged(qualityOfferVisible)
        onDispose { viewModel.onSegmentPillCoveredChanged(false) }
    }
    val latestSegmentSkipState by rememberUpdatedState(visibleSegmentSkipState)
    val latestSegmentKind by rememberUpdatedState(manualSkipTarget?.kind)
    // The intro, recap and credits skip pills and Next Up outrank the
    // buffering pill: it hides (its timer frozen) while any of them shows.
    // As displayed: in a room the intro pill shows only to members who may
    // seek, and the marker pill only when its own gates allow. A skip pill
    // that returned with the controls counts too. The HUD shows no pill, so
    // the buffering pill waits there the same way. Picture in picture is
    // reported on its own below: an undo pill runs on unseen there. Leaving
    // the player otherwise pauses or closes it.
    val bufferingPillBlocked = visibleIntroSkipState.isVisible || visibleSegmentSkipState.isVisible ||
        state.showNextUp || state.hudOpen
    LaunchedEffect(bufferingPillBlocked) {
        viewModel.onOtherPillDisplayed(bufferingPillBlocked)
    }
    LaunchedEffect(isInPictureInPictureMode) {
        viewModel.onPlayerViewHiddenChanged(isInPictureInPictureMode)
    }
    val latestRoomSnapshot by rememberUpdatedState(roomSnapshot)
    val latestShowPartyPanel by rememberUpdatedState(showPartyPanel)
    val selectTvSubtitle: (SubtitleIdentity) -> Unit = { identity ->
        subtitleFocusedStableId = tvSubtitleOptionStableId(identity)
        viewModel.selectSubtitleOption(identity)
    }
    val labelResources = tvLabelResources()
    val subtitlePresentation = buildTvSubtitleHudPresentation(
        options = remember(
            state.subtitleUrls,
            state.subtitleTracks,
            state.preferredTextLanguage,
            labelResources,
            LocaleFormat.interfaceLocale(),
        ) {
            buildTvSubtitleHudOptions(
                subtitleUrls = state.subtitleUrls,
                subtitleTracks = state.subtitleTracks,
                preferredLanguage = state.preferredTextLanguage,
                resources = labelResources,
            )
        },
        committedIdentity = state.committedSubtitleIdentity,
        pendingIdentity = state.pendingSubtitleIdentity,
        hudOpen = state.hudOpen,
        focusedStableId = subtitleFocusedStableId,
        resources = labelResources,
        onSelect = selectTvSubtitle,
        onFocused = { stableId -> subtitleFocusedStableId = stableId },
    ).let { menu -> liveSubtitles.track?.let { menu.withLiveSubtitle(it.menuLabel()) } ?: menu }

    fun requestIdleOverlayFocus(target: TvIdleOverlayFocusTarget) {
        idleOverlayFocusRequest = TvIdleOverlayFocusRequest(
            target = target,
            nonce = idleOverlayFocusRequest.nonce + 1,
        )
    }

    // Search and AI decide whether a title without subtitle tracks gets a
    // Subtitles button, so they are read when the file is known, not only
    // when that menu opens.
    LaunchedEffect(state.mediaFileId) {
        if (state.mediaFileId != null) viewModel.probeSubtitleCapabilities()
    }

    // The menu buttons beside the timeline. Audio is gated on the catalog,
    // not on what this stream delivered: a transcode collapses the tracks to
    // one. A Watch Party leaves the subtitle and audio menus as they are.
    val canSearchSubtitles = state.mediaFileId != null && subtitleSearch.providerAvailable == true
    val canMakeSubtitles = state.mediaFileId != null &&
        (aiTranslate.status.enabled || aiTranslate.status.transcribeEnabled)
    val audioDelayAvailable = audioOutputPath.allowsAudioDelay(
        planClaimsPassthrough = state.playbackPlan?.claims?.audio?.passthrough,
    )
    val playerMenus = tvPlayerMenuControls(
        audioTrackCount = (
            state.fileVersions.firstOrNull { it.fileId == (state.selectedFileId ?: state.mediaFileId) }
                ?: state.fileVersions.firstOrNull()
            )?.audioTracks.orEmpty().size,
        audioDelayAvailable = audioDelayAvailable,
        hasSubtitleTracks = subtitlePresentation.rows.any { row -> row.identity != SubtitleIdentity.Off },
        canFindSubtitles = canSearchSubtitles || canMakeSubtitles,
    )
    val latestPlayerMenus by rememberUpdatedState(playerMenus)

    fun openPlayerMenu(menu: TvPlayerMenu) {
        hudMenu = menu
        playbackDetail = null
        viewModel.openHUD()
    }

    // Moving the subtitles takes the remote until Select or Back, or until
    // the picture they are on goes away.
    var movingSubtitles by rememberSubtitleMoving(
        state.contentId, state.streamUrl, state.isLoading, state.error, state.showNextUp,
        isInPictureInPictureMode, roomSnapshot?.upNext != null,
    )
    // The Subtitles menu opens on its Position row when a move just ended.
    var subtitleMenuAtPosition by remember { mutableStateOf(false) }
    fun startMovingSubtitles() {
        viewModel.closeHUD()
        viewModel.setControlsVisible(false)
        movingSubtitles = true
    }
    fun finishMovingSubtitles() {
        if (!movingSubtitles) return
        movingSubtitles = false
        subtitleMenuAtPosition = true
        viewModel.setControlsVisible(true)
        openPlayerMenu(TvPlayerMenu.Subtitles)
    }
    val subtitlesHaveFixedPlace by subtitleManager.fixedPlace.collectAsState()
    LaunchedEffect(subtitlesHaveFixedPlace) {
        if (subtitlesHaveFixedPlace) movingSubtitles = false
    }
    LaunchedEffect(state.hudOpen) {
        if (!state.hudOpen) subtitleMenuAtPosition = false
    }
    DisposableEffect(viewModel) { onDispose { viewModel.subtitlePosition.flush() } }
    LaunchedEffect(viewModel) {
        viewModel.subtitlePosition.saveFailed.collect { failed ->
            if (!failed) return@collect
            Toast.makeText(context, CommonR.string.player_subtitles_move_saveFailed, Toast.LENGTH_LONG).show()
            viewModel.subtitlePosition.dismissSaveFailed()
        }
    }

    // A track refresh or provider probe can take away the open menu's
    // button; the menu goes with it (tvOS TVPlayerInfoHUD.needsDismissal).
    LaunchedEffect(state.hudOpen, hudMenu, playerMenus) {
        if (state.hudOpen && hudMenu != TvPlayerMenu.Info && hudMenu !in playerMenus) viewModel.closeHUD()
    }

    // A menu that closes onto the controls hands focus back to its button
    // (tvOS TVPlayerControls).
    var hudWasOpen by remember { mutableStateOf(false) }
    LaunchedEffect(state.hudOpen) {
        if (state.hudOpen) {
            hudWasOpen = true
            return@LaunchedEffect
        }
        if (!hudWasOpen) return@LaunchedEffect
        hudWasOpen = false
        playbackDetail = null
        val current = viewModel.uiState.value
        if (!current.showControls || current.showNextUp) return@LaunchedEffect
        val target = tvTransportTargetAfterMenu(menu = hudMenu, menus = latestPlayerMenus)
        requestIdleOverlayFocus(target?.let { TvIdleOverlayFocusTarget.Button(it) } ?: TvIdleOverlayFocusTarget.Scrubber)
    }

    fun handleIntroPromptSelect(): Boolean {
        val playerState = viewModel.uiState.value
        if (!latestIntroSkipState.isVisible) return false
        // The controller decides where Select goes — the intro's end for the
        // `ask` offer, its start for `always`'s undo — and resolves the intro.
        // In a room the pill only shows to members who may seek, and its Skip
        // is a room seek; permission is checked BEFORE resolving, so a refused
        // press leaves the pill (and the intro) exactly as it was.
        if (watchParty != null) {
            if (!watchParty.canSeek()) return true
            val target = viewModel.onSelectIntroPrompt() ?: return false
            if (!watchParty.seek(target, RoomTransportIntent.SkipIntro)) return false
        } else {
            val soloTarget = viewModel.onSelectIntroPrompt() ?: return false
            if (!devices.transport(viewModel.uiState.value.sessionId, "seek", soloTarget)) viewModel.seekImmediate(soloTarget)
        }
        // The pill unmounts with the intro state, taking its focus with it, so
        // aim at the scrubber (where Down from the pill goes). Only with the
        // controls up: otherwise the overlay owning the scrubber isn't composed.
        if (playerState.showControls) {
            requestIdleOverlayFocus(TvIdleOverlayFocusTarget.Scrubber)
        }
        return true
    }

    // Root Select while the buffering pill shows: the action that has focus,
    // so "Keep quality" works, else the pill's primary action.
    fun handleBufferingSelect(): Boolean = when (bufferingPillFocusedAction) {
        TvBufferingPillAction.Lower -> {
            viewModel.onBufferingLower()
            true
        }
        TvBufferingPillAction.Keep -> {
            viewModel.onBufferingKeep()
            true
        }
        TvBufferingPillAction.Restore -> {
            viewModel.onBufferingRestore()
            true
        }
        null -> viewModel.onBufferingSelectPrimary()
    }

    // A pill takes its focus with it when it hides. Aim where the intro
    // pill's dismissal does: the scrubber with the controls up, otherwise the
    // player root, which must own focus while the overlay is hidden.
    suspend fun refocusAfterPillHides() {
        // Under an error screen, its first button stands in for the root.
        // Asked on each attempt: an error can arrive while this waits, and a
        // request to the root would then land on a button picked by geometry.
        fun errorShown() = viewModel.uiState.value.error != null
        if (viewModel.uiState.value.showControls && !errorShown()) {
            requestIdleOverlayFocus(TvIdleOverlayFocusTarget.Scrubber)
        } else {
            requestFocusUntilObserved(
                maxAttempts = TvContentInitialFocusMaxAttempts,
                awaitAttempt = { withFrameNanos { } },
                requestFocus = { (if (errorShown()) errorFocus else rootFocus).requestFocus(FocusDirection.Enter) },
                isFocused = { if (errorShown()) errorHasFocus else playerRootHasFocus },
            )
        }
    }
    var bufferingPillHeldFocus by remember { mutableStateOf(false) }
    LaunchedEffect(bufferingPill.isVisible) {
        if (bufferingPill.isVisible || !bufferingPillHeldFocus) return@LaunchedEffect
        bufferingPillHeldFocus = false
        refocusAfterPillHides()
    }
    // The same for the skip pills: one that times out or leaves its range
    // while focused would otherwise strand focus with the controls up, where
    // Left/Right then do nothing (silo-android#926). Tracked per pill, since
    // the intro pill can hand straight over to the recap or credits pill.
    val refocusAfterSkipPillHides: suspend () -> Unit = {
        // The HUD and Up Next replace the pills and own focus themselves.
        val current = viewModel.uiState.value
        if (!current.hudOpen && !current.showNextUp) refocusAfterPillHides()
    }
    // A timed pill that runs out with the controls up stays, untimed, and
    // gives up its focus: the form change refocuses as hiding does.
    val onIntroPillFocusChanged = rememberRefocusWhenPillChanges(
        form = visibleIntroSkipState.pillForm,
        refocus = refocusAfterSkipPillHides,
    )
    val onMarkerPillFocusChanged = rememberRefocusWhenPillChanges(
        form = visibleSegmentSkipState.pillForm,
        refocus = refocusAfterSkipPillHides,
    )
    val onBufferingPillFocusChanged: (TvBufferingPillAction?) -> Unit = remember(viewModel) {
        { action ->
            bufferingPillFocusedAction = action
            if (action != null) {
                bufferingPillHeldFocus = true
            } else if (viewModel.bufferingPill.value.isVisible) {
                // Focus moved off a pill that stays up (or a menu covered it).
                bufferingPillHeldFocus = false
            }
        }
    }

    // The recap or credits pill's Select, timed or returned: the same shape
    // as the intro pill's, with permission checked before the range resolves.
    fun handleSegmentPromptSelect(): Boolean {
        val current = viewModel.uiState.value
        if (!latestSegmentSkipState.isVisible) return false
        if (watchParty != null) {
            if (!watchParty.canSeek()) return true
            val target = viewModel.onSelectSegmentPrompt() ?: return false
            val intent = if (latestSegmentKind == ManualMarkerKind.Recap) RoomTransportIntent.SkipRecap else RoomTransportIntent.Seek
            if (!watchParty.seek(target, intent)) return false
        } else {
            val target = viewModel.onSelectSegmentPrompt() ?: return false
            if (!devices.transport(viewModel.uiState.value.sessionId, "seek", target)) viewModel.seekImmediate(target)
        }
        if (current.showControls) requestIdleOverlayFocus(TvIdleOverlayFocusTarget.Scrubber)
        return true
    }

    TvRemoteActionOffers(
        remoteActions, state, visibleIntroSkipState, visibleSegmentSkipState, latestSegmentKind,
        watchParty == null,
        { watchParty?.canSeek() != false && handleIntroPromptSelect() },
        { watchParty?.canSeek() != false && handleSegmentPromptSelect() },
        viewModel::playNextEpisodeNow, viewModel::keepWatchingFromRemote,
    )

    fun armQuickSkipCapture() {
        quickSkipCaptureJob?.cancel()
        quickSkipCaptureGeneration = if (quickSkipCaptureGeneration == Long.MAX_VALUE) {
            1L
        } else {
            quickSkipCaptureGeneration + 1L
        }
        val generation = quickSkipCaptureGeneration
        quickSkipCaptureActive = true
        quickSkipCaptureJob = cleanPlaybackSeekScope.launch {
            delay(CLEAN_QUICK_SKIP_CAPTURE_MS)
            if (quickSkipCaptureGeneration == generation) {
                quickSkipCaptureActive = false
                quickSkipCaptureJob = null
            }
        }
    }

    fun performRelativeSeek(
        deltaMs: Long,
        snapshot: RoomSnapshot?,
        revealControls: Boolean,
        captureQuickSkipBurst: Boolean = false,
    ): Boolean {
        val controller = mediaController ?: return true
        val playerState = viewModel.uiState.value
        val duration = playerState.duration.takeIf { it > 0.0 }
            ?: if (playerState.playbackPlan == null) controller.duration / 1000.0 else 0.0
        val deltaSec = deltaMs / 1000.0
        val origin = watchParty?.playback?.relativeSeekOrigin(playerState.position)
            ?: devices.relativeSeekOrigin(playerState.sessionId, playerState.position)
        val requested = (origin + deltaSec).coerceAtLeast(0.0)
            .let { if (duration > 0.0) it.coerceAtMost(duration) else it }
        val group = if (watchParty == null) devices.routeGroupCommand(playerState.sessionId, "seek", requested) else null
        if (group == false || (watchParty != null && !watchParty.seek(requested))) return true
        val solo = watchParty == null && group == null
        val targetSec = if (solo) viewModel.onSkipBy(deltaSec) else requested
        if (revealControls) {
            if (!playerState.showControls) {
                requestIdleOverlayFocus(TvIdleOverlayFocusTarget.Scrubber)
            }
            viewModel.setControlsVisible(true)
        }
        // Solo skips accumulate locally. A room or group accepts each press
        // against its latest target, even before the live player catches up.
        val burstDeltaSec = viewModel.quickSkipBurstOriginSec
            ?.takeIf { solo }
            ?.let { targetSec - it }
            ?: (targetSec - origin)
        skipSeekFeedback = SkipSeekFeedback(
            deltaSeconds = burstDeltaSec.roundToInt(),
            targetSec = targetSec,
            durationSec = duration.coerceAtLeast(0.0),
            nonce = (skipSeekFeedback?.nonce ?: 0) + 1,
        )
        if (captureQuickSkipBurst && watchParty == null) {
            armQuickSkipCapture()
        }
        return true
    }

    // The scrubber's tap skip, shared with the skip pills.
    fun overlaySkip(direction: Int) {
        if (!canSeekInRoom) return
        performRelativeSeek(
            if (direction < 0) -resolvedSkipBackMs() else resolvedSkipForwardMs(),
            roomSnapshot,
            revealControls = true,
        )
    }

    fun clearPendingCleanSeekPress() {
        cleanSeekHoldJob?.cancel()
        cleanSeekHoldJob = null
        pendingCleanSeekDirection = 0
        pendingCleanSeekBecameHold = false
        pendingCleanSeekAllowsHold = false
    }

    fun stopCleanPlaybackSeek() {
        cleanSeekTickJob?.cancel()
        cleanSeekTickJob = null
        cleanSeekRampJob?.cancel()
        cleanSeekRampJob = null
        cleanSeekRate = 0
        cleanSeekAdjustmentDirection = 0
        cleanSeekAdjustmentRepeated = false
        clearPendingCleanSeekPress()
    }

    fun beginCleanPlaybackSeek(direction: Int, snapshot: RoomSnapshot?) {
        pendingCleanSeekBecameHold = true
        if (cleanSeekRate != 0 || mediaController == null) return
        if (watchParty != null && !watchParty.canSeek()) {
            // Guests never seek: say so instead of scanning a preview nobody can commit.
            val denied = org.siloserver.silo.watchtogether.RoomPlaybackNotice.Denied(RoomTransportIntent.Seek)
            viewModel.showPlayerMessage(
                org.siloserver.silo.common.player.watchparty.watchPartyNoticeText(denied),
                textRes = org.siloserver.silo.common.player.watchparty.watchPartyNoticeRes(denied),
            )
            return
        }

        skipSeekFeedback = null
        quickSkipCaptureJob?.cancel()
        quickSkipCaptureJob = null
        quickSkipCaptureActive = false
        cleanSeekPreviewSec = (
            watchParty?.playback?.relativeSeekOrigin(viewModel.uiState.value.position)
                ?: viewModel.uiState.value.position
            ).coerceAtLeast(0.0)
        val sign = if (direction < 0) -1 else 1
        cleanSeekRate = TvSeekRateLadder.BASE_RATE * sign

        cleanSeekTickJob?.cancel()
        cleanSeekTickJob = cleanPlaybackSeekScope.launch {
            var lastTickAt = SystemClock.elapsedRealtime()
            while (isActive && cleanSeekRate != 0) {
                val now = SystemClock.elapsedRealtime()
                cleanSeekPreviewSec = advanceCleanPlaybackSeekPreview(
                    previewSec = cleanSeekPreviewSec,
                    durationSec = viewModel.uiState.value.duration,
                    rate = cleanSeekRate,
                    elapsedMillis = now - lastTickAt,
                )
                lastTickAt = now
                delay(TvSeekRateLadder.TICK_MILLIS)
            }
        }

        // Sustained ramp, Apple `startHoldSeekAutoRamp`: 1 → 2 → 4 → 8 on a
        // 1.2s beat, then the viewer taps to go faster. Each step only fires
        // while the rate is still the one the previous step left, so a tap
        // in the meantime (which is the viewer driving) wins.
        cleanSeekRampJob?.cancel()
        cleanSeekRampJob = cleanPlaybackSeekScope.launch {
            var previous = TvSeekRateLadder.BASE_RATE * sign
            for (magnitude in TvSeekRateLadder.rampRates) {
                delay(TvSeekRateLadder.RAMP_STEP_MILLIS)
                if (cleanSeekRate != previous) return@launch
                cleanSeekRate = magnitude * sign
                previous = cleanSeekRate
            }
        }
    }

    // Left/Right on a skip pill with the controls up (while they're hidden the
    // remote bridge takes them first) seek as with the controls hidden: a tap
    // skips by the seek interval, a hold starts the hold seek. Focus stays on
    // the pill; if the seek takes it away, focus moves on with it.
    fun handleSkipPillSeek(direction: Int, hold: Boolean) {
        // The pill can outlive the picture (an error, a reload); there the
        // remote does nothing, as in the bridge, rather than move the resume point.
        val current = viewModel.uiState.value
        if (current.streamUrl == null || current.isLoading || current.error != null || current.awaitingFirstFrame) return
        if (hold) beginCleanPlaybackSeek(direction, latestRoomSnapshot) else overlaySkip(direction)
    }

    fun beginCleanSeekPress(direction: Int, allowsHold: Boolean) {
        cleanSeekHoldJob?.cancel()
        pendingCleanSeekGeneration = if (pendingCleanSeekGeneration == Long.MAX_VALUE) {
            1L
        } else {
            pendingCleanSeekGeneration + 1L
        }
        val generation = pendingCleanSeekGeneration
        pendingCleanSeekDirection = direction
        pendingCleanSeekBecameHold = false
        pendingCleanSeekAllowsHold = allowsHold
        cleanSeekHoldJob = if (allowsHold) {
            cleanPlaybackSeekScope.launch {
                delay(CLEAN_SEEK_HOLD_THRESHOLD_MS)
                if (pendingCleanSeekGeneration == generation &&
                    pendingCleanSeekDirection == direction &&
                    !viewModel.uiState.value.showControls &&
                    !viewModel.uiState.value.showNextUp
                ) {
                    beginCleanPlaybackSeek(direction, latestRoomSnapshot)
                }
            }
        } else {
            null
        }
    }

    fun finishCleanSeekPress(
        direction: Int,
        pressDurationMs: Long,
        snapshot: RoomSnapshot?,
    ): Boolean {
        if (pendingCleanSeekDirection != direction) return true
        if (!pendingCleanSeekBecameHold &&
            shouldEnterCleanPlaybackSeekHold(pendingCleanSeekAllowsHold, pressDurationMs)
        ) {
            // Coroutine dispatch can be delayed under UI load. Classify from
            // the event timestamps as a fallback so a real 300ms hold never
            // degrades into an accidental quick skip.
            beginCleanPlaybackSeek(direction, snapshot)
        }
        val becameHold = pendingCleanSeekBecameHold
        clearPendingCleanSeekPress()
        if (!becameHold) {
            performRelativeSeek(
                deltaMs = if (direction < 0) -resolvedSkipBackMs() else resolvedSkipForwardMs(),
                snapshot = snapshot,
                revealControls = true,
                captureQuickSkipBurst = true,
            )
        }
        return true
    }

    fun adjustCleanPlaybackSeek(adjustment: Int) {
        cleanSeekRampJob?.cancel()
        cleanSeekRampJob = null
        cleanSeekRate = adjustedCleanPlaybackSeekRate(
            currentRate = cleanSeekRate,
            adjustment = adjustment,
        )
    }

    fun commitCleanPlaybackSeek(snapshot: RoomSnapshot?) {
        val targetSec = cleanSeekPreviewSec
        stopCleanPlaybackSeek()
        if (watchParty != null) {
            watchParty.seek(targetSec)
        } else {
            if (!devices.transport(viewModel.uiState.value.sessionId, "seek", targetSec)) viewModel.seekImmediate(targetSec)
        }
        requestIdleOverlayFocus(TvIdleOverlayFocusTarget.Scrubber)
        viewModel.setControlsVisible(true)
    }

    val latestVideoBackend by rememberUpdatedState(videoBackend)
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
            // Stop + clear the service player before releasing the controller.
            // Releasing alone only disconnects this client; the session player in
            // SiloPlaybackService keeps running (background playback after
            // leaving the screen). MainTvActivity declares configChanges, so this
            // dispose only fires on a real screen exit, not a config change.
            // A player screen that replaced this one may already have mounted
            // its stream: that one is left playing. Mirrors phone PlayerScreen's dispose.
            stopSessionPlayerOnScreenExit(
                player = activePlayerHolder.player.value,
                ownMountInstanceId = latestVideoBackend?.activeMountInstanceId,
            )
            mediaController?.release()
            mediaController = null
            if (!future.isDone) future.cancel(true)
        }
    }

    // The last Back press a pill answered in the key bridge: [0] its downTime,
    // [1] the eventTime of its latest key event the bridge saw, [2] 1 until
    // the bridge sees it released. Where the system also delivers that press
    // to the BackHandler below, the pill is already gone by then, so the
    // handler has to recognise the press instead of acting on it again
    // (hiding the controls or leaving). The handler runs on release, which
    // can reach it before the bridge, so a press held past the window still
    // counts while the bridge has not seen it end.
    val pillAnsweredBackPress = remember { longArrayOf(-1L, -1L, 0L) }
    fun consumePillAnsweredBackPress(): Boolean {
        if (pillAnsweredBackPress[0] < 0) return false
        val sinceLastEvent = SystemClock.uptimeMillis() - pillAnsweredBackPress[1]
        val window = if (pillAnsweredBackPress[2] == 1L) PILL_BACK_PRESS_HELD_MS else PILL_BACK_PRESS_WINDOW_MS
        if (sinceLastEvent > window) return false
        pillAnsweredBackPress[0] = -1L
        return true
    }

    // More-specific overlays register their own BackHandlers later in the
    // composition and therefore run first. This screen callback owns the
    // remaining player-state ladder on Android 16, where KEYCODE_BACK is no
    // longer dispatched to apps targeting API 36.
    BackHandler {
        TvFocusLog.d {
            "player BackHandler hudOpen=${state.hudOpen} showControls=${state.showControls} " +
                "scrubbing=${state.isScrubbing} menu=$hudMenu detail=$playbackDetail " +
                "cleanSeek=$cleanSeekRate paused=${state.isPaused}"
        }
        val step = tvPlayerBackStep(
            TvPlayerBackState(
                cleanSeeking = cleanSeekRate != 0,
                scrubbing = state.isScrubbing,
                introPromptTimed = latestIntroSkipState.isTimed,
                segmentPromptTimed = latestSegmentSkipState.isTimed,
                bufferingPillVisible = bufferingPill.isVisible,
                qualityOffered = lowerQuality != null,
                showNextUp = state.showNextUp,
                nextUpKeepsWatching = !state.nextUpVideoEnded && !state.isNextUpTransitioning &&
                    (state.nextUpStartFailure == null || state.nextUpEarlyEnd != null),
                hudOpen = state.hudOpen,
                partyPanelOpen = showPartyPanel,
                showControls = state.showControls,
                awaitingFirstFrame = state.awaitingFirstFrame,
                paused = state.isPaused,
                inWatchParty = watchParty != null,
                // As it is at the press, like the rest: the composition can
                // be a frame behind an error that just came or went.
                showingError = state.error != null,
            ),
            pillAnsweredThisPress = ::consumePillAnsweredBackPress,
            bufferingPillTakesBack = viewModel::onBufferingBack,
        )
        when (step) {
            TvPlayerBackStep.Answered -> Unit
            TvPlayerBackStep.StopCleanSeek -> stopCleanPlaybackSeek()
            TvPlayerBackStep.CancelScrub -> viewModel.cancelScrub()
            TvPlayerBackStep.DismissIntroPrompt -> viewModel.onDismissIntroPrompt()
            TvPlayerBackStep.DismissSegmentPrompt -> viewModel.onDismissSegmentPrompt()
            TvPlayerBackStep.DismissQualityOffer -> qualityOffer.dismissed = true
            TvPlayerBackStep.KeepWatching -> viewModel.dismissNextUp()
            TvPlayerBackStep.CloseHud -> viewModel.closeHUD()
            TvPlayerBackStep.ClosePartyPanel -> showPartyPanel = false
            TvPlayerBackStep.HideControls -> viewModel.setControlsVisible(false)
            TvPlayerBackStep.OpenPartyPanel -> showPartyPanel = true
            TvPlayerBackStep.Leave -> leavePlayerOnTv()
        }
    }

    BackHandler(enabled = movingSubtitles) { finishMovingSubtitles() }

    DisposableEffect(viewModel, watchParty) {
        val moveKeys = SubtitleMoveKeys()
        // The downTime of the Back press a pill answered. The rest of that
        // press is the pill's, even after the hidden pill has recomposed: its
        // UP must not reach the transport's Back below.
        var pillBackDownTime = -1L
        val handler: (KeyEvent) -> Boolean = handler@{ event ->
            val playerState = viewModel.uiState.value
            if (event.keyCode == KeyEvent.KEYCODE_BACK) {
                TvFocusLog.d {
                    "player bridge BACK action=${event.action} hudOpen=${playerState.hudOpen} " +
                        "showControls=${playerState.showControls} paused=${playerState.isPaused} " +
                        "cleanSeek=$cleanSeekRate"
                }
                if (event.downTime == pillBackDownTime) {
                    if (event.downTime == pillAnsweredBackPress[0]) {
                        pillAnsweredBackPress[1] = event.eventTime
                        if (event.action == KeyEvent.ACTION_UP) pillAnsweredBackPress[2] = 0L
                    }
                    if (event.action == KeyEvent.ACTION_UP) pillBackDownTime = -1L
                    return@handler true
                }
                // A new press: the mark a pill left for the BackHandler is
                // stale. Where the bridge consumed that press whole, the
                // BackHandler never cleared it, and it would swallow this one.
                if (event.action == KeyEvent.ACTION_DOWN && event.downTime != pillAnsweredBackPress[0]) {
                    pillAnsweredBackPress[0] = -1L
                }
            }
            // Stop leaves the player from every state, overlays and loading
            // included, so no Stop press can reach the Media3 session, whose
            // Player.stop() idles the player and leaves Play unable to resume.
            // In a party it opens the party panel, like Back: a local stop
            // would desync the room.
            if (event.keyCode == KeyEvent.KEYCODE_MEDIA_STOP) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    if (watchParty != null) showPartyPanel = true else leavePlayerOnTv()
                }
                return@handler true
            }
            // Drop a mode switch's Pause before it can reveal controls on its way to the session.
            if (DisplayModeSwitchGuard.shouldIgnorePauseKey(
                    event = event,
                    playWhenReady = activePlayerHolder.player.value?.playWhenReady == true,
                )
            ) {
                return@handler true
            }
            if (movingSubtitles) {
                val action = moveKeys.onKey(event)
                when (action) {
                    is SubtitleMoveKeys.Action.Move -> viewModel.subtitlePosition.move { placement ->
                        val height = subtitleManager.moveLayout.value?.height ?: placement.shownHeight
                        placement.movedBy(action.key.right, action.key.up, height)
                    }
                    SubtitleMoveKeys.Action.Done -> {
                        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
                            // The BackHandler may get this press too.
                            pillAnsweredBackPress[0] = event.downTime
                            pillAnsweredBackPress[1] = event.eventTime
                            pillAnsweredBackPress[2] = 0L
                        }
                        finishMovingSubtitles()
                    }
                    SubtitleMoveKeys.Action.Nothing -> Unit
                    null -> Unit
                }
                // Volume and Play/Pause keep working; no other key seeks or opens anything.
                if (action != null || event.keyCode !in KEYS_WORKING_WHILE_MOVING) return@handler true
            }
            // Until the item's first frame there are no controls to drive, so
            // the remote does nothing but Back (the BackHandler), as during the
            // session request.
            if (playerState.streamUrl == null || playerState.isLoading || playerState.error != null ||
                playerState.awaitingFirstFrame
            ) {
                return@handler false
            }
            val horizontalDirection = when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> -1
                KeyEvent.KEYCODE_DPAD_RIGHT -> 1
                else -> 0
            }

            // Clean-playback seek owns the remote until Select commits or Back
            // cancels. The initial arrow's KeyUp only ends the physical hold;
            // it deliberately does not stop the persistent scan or its ramp.
            if (cleanSeekRate != 0) {
                if (pendingCleanSeekDirection != 0 && horizontalDirection != 0) {
                    if (event.action == KeyEvent.ACTION_UP &&
                        horizontalDirection == pendingCleanSeekDirection
                    ) {
                        clearPendingCleanSeekPress()
                    }
                    return@handler true
                }
                when (event.keyCode) {
                    KeyEvent.KEYCODE_DPAD_LEFT,
                    KeyEvent.KEYCODE_DPAD_RIGHT,
                    -> {
                        when (event.action) {
                            KeyEvent.ACTION_DOWN -> {
                                if (event.repeatCount == 0) {
                                    cleanSeekAdjustmentDirection = horizontalDirection
                                    cleanSeekAdjustmentRepeated = false
                                } else if (cleanSeekAdjustmentDirection == horizontalDirection) {
                                    cleanSeekAdjustmentRepeated = true
                                }
                            }
                            KeyEvent.ACTION_UP -> {
                                val pressDurationMs =
                                    (event.eventTime - event.downTime).coerceAtLeast(0L)
                                val wasTap = cleanSeekAdjustmentDirection == horizontalDirection &&
                                    isCleanPlaybackSeekAdjustmentTap(
                                        repeated = cleanSeekAdjustmentRepeated,
                                        pressDurationMs = pressDurationMs,
                                    )
                                cleanSeekAdjustmentDirection = 0
                                cleanSeekAdjustmentRepeated = false
                                if (wasTap) adjustCleanPlaybackSeek(horizontalDirection)
                            }
                        }
                        return@handler true
                    }
                    KeyEvent.KEYCODE_DPAD_CENTER,
                    KeyEvent.KEYCODE_ENTER,
                    KeyEvent.KEYCODE_NUMPAD_ENTER,
                    -> {
                        if (event.action == KeyEvent.ACTION_UP) {
                            commitCleanPlaybackSeek(latestRoomSnapshot)
                        }
                        return@handler true
                    }
                    KeyEvent.KEYCODE_BACK -> {
                        if (event.action == KeyEvent.ACTION_UP) {
                            stopCleanPlaybackSeek()
                        }
                        return@handler true
                    }
                    // Match Apple's focus sink: Up/Down do nothing during a
                    // persistent seek instead of moving focus underneath it.
                    KeyEvent.KEYCODE_DPAD_UP,
                    KeyEvent.KEYCODE_DPAD_DOWN,
                    -> return@handler true
                }
            }

            // A Down/Up pair that began while controls were hidden remains ours
            // until it is classified. Repeats are consumed; release before
            // 300ms becomes the normal -10/+30 quick-skip path.
            if (pendingCleanSeekDirection != 0 && horizontalDirection != 0) {
                return@handler if (event.action == KeyEvent.ACTION_UP) {
                    finishCleanSeekPress(
                        direction = horizontalDirection,
                        pressDurationMs = (event.eventTime - event.downTime).coerceAtLeast(0L),
                        snapshot = latestRoomSnapshot,
                    )
                } else {
                    true
                }
            }

            // Keep ownership briefly after revealing controls so another rapid
            // Down/Up pair still reaches TvPlayerViewModel.onSkipBy and extends
            // its 200ms trailing-edge accumulator. Once this window expires,
            // Left/Right falls through to the focused scrubber as normal.
            if (quickSkipCaptureActive && horizontalDirection != 0) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    beginCleanSeekPress(direction = horizontalDirection, allowsHold = false)
                }
                return@handler true
            }

            val action = tvPlayerRemoteKeyAction(
                keyCode = event.keyCode,
                action = event.action,
                repeatCount = event.repeatCount,
                // With the transport overlay or Up Next on screen, Left/Right
                // belong to Compose focus navigation, not seeking.
                dpadHorizontalSeek = !playerState.showControls && !playerState.showNextUp,
                // Same condition, different job: Down opens Info only from
                // clean playback. The HUD-open and modal cases never reach the
                // dispatch below — the guard beneath this call returns first.
                dpadDownOpensInfo = !playerState.showControls && !playerState.showNextUp,
                metaState = event.metaState,
            )
            // Apple parity (TVPlayerControls.rearmAutoHideOnFocusMove): any key
            // activity while the overlay is up re-arms the 5s auto-hide so the
            // menu can't vanish out from under the user mid-navigation. Bumps
            // the visibility nonce only — the event still falls through.
            if (event.action == KeyEvent.ACTION_DOWN && playerState.showControls) {
                viewModel.setControlsVisible(true)
            }
            if (playerState.hudOpen || latestShowPartyPanel ||
                // The Up-Next overlay is a focus-trapping Compose surface that
                // owns its own remote input (Play Now / Keep Watching / Back) —
                // don't let the transport bridge toggle play/pause underneath it.
                playerState.showNextUp
            ) {
                // While the Up-Next overlay is visible, swallow media Play/Pause
                // keys here so they can't reach Media3 / the system media-key
                // fallback and toggle playback underneath the countdown. The
                // overlay's own buttons (Play Now / Keep Watching) drive the
                // transition. D-pad and other keys still fall through (false) so
                // the overlay's focused buttons keep receiving navigation input.
                if (playerState.showNextUp &&
                    (action == TvPlayerRemoteKeyAction.PlayPause ||
                        action == TvPlayerRemoteKeyAction.ConsumeOnly)
                ) {
                    return@handler true
                }
                return@handler false
            }

            // Back takes a timed skip pill down and resolves its range.
            // Consumed so the press cannot also hide the controls or exit
            // playback; afterwards no timed pill is showing, so a second Back
            // behaves normally. The pill that returned with the controls does
            // not take Back. Mirrors the BackHandler ladder's priority: a scrub
            // or clean seek owns Back first, so the pill must not swallow it
            // here on older Android and leave the scrub running.
            val timedSkipPillDismiss: (() -> Boolean)? = when {
                latestIntroSkipState.isTimed -> viewModel::onDismissIntroPrompt
                latestSegmentSkipState.isTimed -> viewModel::onDismissSegmentPrompt
                else -> null
            }
            if (timedSkipPillDismiss != null &&
                event.keyCode == KeyEvent.KEYCODE_BACK &&
                cleanSeekRate == 0 &&
                !state.isScrubbing
            ) {
                // Both phases are consumed: a leaked ACTION_UP would reach the
                // activity's back dispatcher. The latch keeps the UP once the
                // pill has gone.
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    timedSkipPillDismiss()
                    pillBackDownTime = event.downTime
                    pillAnsweredBackPress[0] = event.downTime
                    pillAnsweredBackPress[1] = event.eventTime
                    pillAnsweredBackPress[2] = 1L
                }
                return@handler true
            }

            // The buffering pill takes Back at the same rank: Keep quality on
            // the prompt, hide on the undo. The DOWN is consumed only when the
            // pill took it; the rest of the press stays with the pill, through
            // the latch once the pill has gone, so it cannot hide the controls
            // or reach the activity's back dispatcher.
            if (bufferingPill.isVisible &&
                event.keyCode == KeyEvent.KEYCODE_BACK &&
                cleanSeekRate == 0 &&
                !state.isScrubbing
            ) {
                if (event.action != KeyEvent.ACTION_DOWN || event.repeatCount != 0) return@handler true
                if (viewModel.onBufferingBack()) {
                    pillBackDownTime = event.downTime
                    pillAnsweredBackPress[0] = event.downTime
                    pillAnsweredBackPress[1] = event.eventTime
                    pillAnsweredBackPress[2] = 1L
                    return@handler true
                }
            }

            // D-pad directions deliberately do NOT touch the pill: the contract
            // says focus moves as normal and the timer keeps running, so the
            // viewer can look at the transport without losing the offer.

            // Except within the buffering prompt: with one of its actions
            // focused, Left/Right move between them (the pill keeps focus from
            // escaping sideways) instead of starting a clean-playback seek.
            if (horizontalDirection != 0 &&
                bufferingPill is BufferingQualityPill.Prompt &&
                bufferingPillFocusedAction != null
            ) {
                return@handler false
            }

            if (!playerState.showControls && !playerState.showNextUp && horizontalDirection != 0) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    beginCleanSeekPress(direction = horizontalDirection, allowsHold = true)
                }
                return@handler true
            }

            if (event.action == KeyEvent.ACTION_DOWN &&
                event.repeatCount == 0 &&
                latestIntroSkipState.isTimed &&
                // Only while the transport overlay is hidden: with controls up
                // a focused button owns Select — hijacking it here made every
                // OK press skip the intro for the whole intro window.
                !playerState.showControls &&
                event.keyCode in setOf(
                    KeyEvent.KEYCODE_DPAD_CENTER,
                    KeyEvent.KEYCODE_ENTER,
                    KeyEvent.KEYCODE_NUMPAD_ENTER,
                )
            ) {
                return@handler handleIntroPromptSelect()
            }

            // The recap and credits pill takes root Select only while its timer
            // runs. After it, OK is normal Select again: it shows the controls
            // (the unmapped-key branch below) and skips nothing. A press that
            // lands as the timer runs out, before the screen has recomposed,
            // finds no pill to act on and falls through to that branch too.
            if (latestSegmentSkipState.isTimed && !playerState.showControls &&
                !playerState.isScrubbing && cleanSeekRate == 0 &&
                event.keyCode in setOf(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER)
            ) {
                val initialPress = event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0
                if (!initialPress || handleSegmentPromptSelect()) return@handler true
            }

            // The buffering pill, below the segment-skip pills that outrank
            // it, and likewise only while the transport is hidden. A focused
            // pill action takes Select here rather than through Compose: the
            // root's preview handler would reveal the controls on the press,
            // and their focus could land before the click did.
            if (event.action == KeyEvent.ACTION_DOWN &&
                event.repeatCount == 0 &&
                bufferingPill.isVisible &&
                !playerState.showControls &&
                event.keyCode in setOf(
                    KeyEvent.KEYCODE_DPAD_CENTER,
                    KeyEvent.KEYCODE_ENTER,
                    KeyEvent.KEYCODE_NUMPAD_ENTER,
                )
            ) {
                if (handleBufferingSelect()) return@handler true
            }

            // The lower-quality offer owns OK and Back while the transport is
            // hidden, like the intro pill.
            val offeredQuality = latestLowerQuality
            if (offeredQuality != null && !playerState.showControls && event.repeatCount == 0) {
                when (event.keyCode) {
                    KeyEvent.KEYCODE_DPAD_CENTER,
                    KeyEvent.KEYCODE_ENTER,
                    KeyEvent.KEYCODE_NUMPAD_ENTER,
                    -> {
                        if (event.action == KeyEvent.ACTION_DOWN) {
                            qualityOffer.dismissed = true
                            switchTvPlaybackQuality(viewModel, watchParty, offeredQuality.id, roomOffer = true)
                        }
                        return@handler true
                    }
                    KeyEvent.KEYCODE_BACK -> {
                        if (event.action == KeyEvent.ACTION_DOWN) qualityOffer.dismissed = true
                        return@handler true
                    }
                }
            }

            // Back while PLAYING with the transport overlay up: hide the
            // overlay HERE, at the key-dispatch bridge, before Compose's
            // focus system can eat the press as a button focus-deselection
            // (QA 2026-07-08: Back on a focused control deselected the button
            // instead of dismissing the overlay). Paused/room/dialog cases
            // stay with the BackHandler's stepping logic.
            if (event.keyCode == KeyEvent.KEYCODE_BACK &&
                playerState.showControls &&
                !playerState.isPaused &&
                !playerState.hudOpen &&
                !playerState.showNextUp &&
                !latestShowPartyPanel
            ) {
                if (event.action == KeyEvent.ACTION_UP) {
                    // While scrubbing, Back cancels the in-flight scrub (drop the
                    // preview, keep playing) rather than hiding the whole overlay.
                    if (playerState.isScrubbing) {
                        viewModel.cancelScrub()
                    } else {
                        viewModel.setControlsVisible(false)
                    }
                }
                return@handler true
            }

            when (action) {
                TvPlayerRemoteKeyAction.PlayPause -> {
                    viewModel.togglePlayback(devices, watchParty)
                    viewModel.setControlsVisible(true)
                    requestIdleOverlayFocus(TvIdleOverlayFocusTarget.Transport)
                    true
                }
                TvPlayerRemoteKeyAction.FocusTransport -> {
                    // Down moves focus down to the transport row. On the row
                    // there is nothing below, so focus stays where it is:
                    // Info opens with Down only while the controls are hidden.
                    if (!playerState.showControls || !transportRowHasFocus) {
                        viewModel.setControlsVisible(true)
                        requestIdleOverlayFocus(TvIdleOverlayFocusTarget.Transport)
                    }
                    true
                }
                TvPlayerRemoteKeyAction.SkipBack ->
                    performRelativeSeek(-resolvedSkipBackMs(), latestRoomSnapshot, revealControls = true)
                TvPlayerRemoteKeyAction.SkipForward ->
                    performRelativeSeek(resolvedSkipForwardMs(), latestRoomSnapshot, revealControls = true)
                TvPlayerRemoteKeyAction.OpenPlaybackMenu -> {
                    openPlayerMenu(TvPlayerMenu.Playback)
                    true
                }
                TvPlayerRemoteKeyAction.OpenInfo -> {
                    openPlayerMenu(TvPlayerMenu.Info)
                    true
                }
                // Handled above, before the overlay and loading guards.
                TvPlayerRemoteKeyAction.Stop,
                TvPlayerRemoteKeyAction.ConsumeOnly,
                -> true
                null -> {
                    if (
                        event.action == KeyEvent.ACTION_DOWN &&
                        event.keyCode != KeyEvent.KEYCODE_BACK &&
                        !playerState.showControls
                    ) {
                        viewModel.setControlsVisible(true)
                        requestIdleOverlayFocus(TvIdleOverlayFocusTarget.Transport)
                        true
                    } else {
                        false
                    }
                }
            }
        }
        TvPlayerRemoteKeyBridge.install(handler, inWatchParty = watchParty != null)
        onDispose { TvPlayerRemoteKeyBridge.clear(handler) }
    }

    // A subtitle or audio change that failed has to say so. Stage, validation,
    // commit, rollback and mount failures all populated subtitleFailureMessage
    // and nothing ever read it: "Applying…" simply vanished and the tick
    // returned to the previous track, which is indistinguishable from the
    // viewer having imagined pressing it. Audio replans share this adapter, so
    // they were equally silent.
    LaunchedEffect(state.subtitleFailureId) {
        val message = state.subtitleFailureMessage ?: return@LaunchedEffect
        // A catalog string a shared producer named, only while it still belongs to this message.
        val text = state.subtitleFailureRes?.takeIf { it.message == message }?.let { strings.getString(it.res) }
            ?: context.resources.tvPlayerMessage(message)
        Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
        viewModel.onSubtitleFailureShown(state.subtitleFailureId)
    }

    // Apply capability-aware track selection presets. Re-runs on HDMI
    // hot-plug / AVR power cycle so Atmos and DV stay preferred as the sink
    // reports them. Also re-runs when the user flips the HDR toggle in the
    // HUD so the new preference takes effect on the already-mounted player
    // (A.3d-hdr).
    // A speed other than 1x plays only on decoded, untunneled audio (see
    // PlaybackSpeedAudioPolicy). A party ignores the saved speed.
    val decodedAudioForSpeed = watchParty == null && PlaybackSpeedAudioPolicy.needsDecodedAudio(playbackSpeed)
    LaunchedEffect(
        mediaController,
        videoBackend,
        audioCaps,
        state.preferredAudioLanguage,
        state.preferredTextLanguage,
        hdrEnabled,
        dolbyVisionEnabled,
        displayHdr,
        decodedAudioForSpeed,
    ) {
        val backend = videoBackend ?: return@LaunchedEffect
        // Let the audio route settle before asking media3 to reselect.
        //
        // A reselection is resolved by seeking the current media period, and
        // while an audio sink is being torn down and rebuilt there is no such
        // period — the seek then dereferences a null holder and kills playback
        // outright (MediaPeriodHolder.info in seekToCurrentPosition). A KVM
        // switching inputs produces exactly that: HDMI drops or returns, the
        // sink is rebuilt, and capabilities are re-reported mid-rebuild.
        //
        // Guarding by state cannot see this window — the player looks healthy
        // from here throughout, which is why two previous attempts (#182, #186)
        // did not help. Waiting does: this effect restarts on every capability
        // report, so route churn coalesces into a single application once the
        // reports stop. Only capability *changes* wait; the first application
        // for a backend still runs immediately, because startup track selection
        // must not be deferred. A speed change moves no route, so it applies
        // at once unless a settle is already under way.
        delay(
            presetsSettle.waitMs(
                routeInputs = listOf(
                    mediaController,
                    audioCaps,
                    state.preferredAudioLanguage,
                    state.preferredTextLanguage,
                    hdrEnabled,
                    dolbyVisionEnabled,
                    displayHdr,
                ),
                applied = trackPresetsApplied,
            ),
        )
        // With Dolby Vision off, drop DV profiles (except 5 — no watchable
        // base layer) so the DV MIME preference is not added and multi-track
        // content selects the HEVC/HDR10 variant. DolbyVisionPolicy is the
        // single decision source (Apple parity, silo-apple e9bd775).
        val effectiveDisplayHdr = displayHdr.copy(
            dolbyVisionProfiles = org.siloserver.silo.player.DolbyVisionPolicy.advertisableProfiles(
                displayHdr.dolbyVisionProfiles,
                org.siloserver.silo.player.DolbyVisionPolicy.Snapshot(dolbyVisionEnabled = dolbyVisionEnabled),
            ),
        )
        // Only a REAL application counts. The factory skips silently while the
        // player is idle or unmounted; letting that skip flip the flag would
        // reclassify the true first application as a "later capability change"
        // and defer startup track selection by the settle delay.
        if (backend.applyTrackSelection(
                audioCaps = audioCaps,
                displayHdr = effectiveDisplayHdr,
                preferredAudioLanguage = state.preferredAudioLanguage,
                preferredTextLanguage = state.preferredTextLanguage,
                hdrEnabled = hdrEnabled,
                decodedAudioForSpeed = decodedAudioForSpeed,
            )
        ) {
            trackPresetsApplied = true
            presetsDecodedAudioForSpeed = decodedAudioForSpeed
        }
    }

    // HDR display-mode switching: attach the controller to the activity window
    // so we can drive `preferredDisplayModeId` when video size / frame rate
    // becomes known. Released on composition dispose.
    DisposableEffect(context) {
        (context as? Activity)?.let { hdrDisplayController.attach(it) }
        onDispose { hdrDisplayController.restore() }
    }

    // Hold the screen awake only while playback is actually advancing. The
    // flag used to be held for the life of the screen, which on a TV meant a
    // paused player suppressed the system screensaver indefinitely — a static
    // image parked on the panel for hours is exactly what burn-in protection
    // exists to prevent. Mirrors the phone player's gate (same user-visible
    // rule: pause long enough and the screensaver takes over, resume and the
    // screen is held again). Buffering counts as playing so a rebuffer at a
    // scene boundary cannot blank the screen mid-watch.
    val keepScreenAwake = !state.isPaused && (state.isPlaying || state.isBuffering)
    DisposableEffect(context, keepScreenAwake) {
        val window = (context as? Activity)?.window
        if (keepScreenAwake) {
            window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose { window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }

    // Lifecycle pausing — send pause to the service when we're backgrounded,
    // and play on when a short trip ends without ON_STOP.
    // In a Watch Party leaving the foreground is a local hold instead: the
    // player pauses, nothing is reported or asked of the room, and the
    // membership survives. Coming back resyncs through the room binding.
    val awayPause = remember(playWhenReadyReconciliationGate) { TvAwayPause(playWhenReadyReconciliationGate) }
    DisposableEffect(
        lifecycleOwner,
        mediaController,
        isInPictureInPictureMode,
        awayPause,
    ) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE,
                Lifecycle.Event.ON_STOP -> if (!isInPictureInPictureMode) {
                    if (watchParty != null) viewModel.holdRoomPlayback(TvRoomHold.Background)
                    mediaController?.let(awayPause::leave)
                    // A TV/Fire TV can stop delivering lifecycle callbacks to
                    // the player while the process remains alive. Pausing
                    // alone leaves the 10s progress reporter heartbeating a
                    // dead server session indefinitely. Leave the player
                    // destination too: the session cannot be resumed after
                    // teardown, and keeping this route mounted would show a
                    // stopped/black player when the activity resumes.
                    //
                    // Not in a Watch Party: the room needs this session, and
                    // backgrounding must never leave the room.
                    if (event == Lifecycle.Event.ON_STOP && !exitRequested && watchParty == null) {
                        stopPlaybackAndExit()
                    }
                }
                Lifecycle.Event.ON_RESUME -> if (watchParty != null) {
                    viewModel.releaseRoomPlayback(TvRoomHold.Background)
                } else if (!exitRequested) {
                    mediaController?.let { awayPause.comeBack(it, viewModel.uiState.value.isPaused) }
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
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
                    mountToken == viewModel.uiState.value.transportMountNonce
                },
                onUnsupportedForMount = { verdict, mountToken ->
                    viewModel.onUnsupportedPlayback(verdict, mountToken)
                },
                forceHdrPassthrough = { viewModel.forceHdrPassthrough.value },
                plannedRoute = {
                    val plan = viewModel.uiState.value.playbackPlan
                    org.siloserver.silo.common.player.plannedVideoRouteFor(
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
                }

                override fun onPlayerError(
                    eventTime: AnalyticsListener.EventTime,
                    error: PlaybackException,
                ) {
                    fun hasStartupTransformStuckEvidence(mountNonce: Long): Boolean {
                        val live = viewModel.uiState.value
                        val mountKey = live.sessionId?.let { sessionId ->
                            mountedPlaybackKey(sessionId, live.streamUrl, live.playbackPlan, mountNonce)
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
                                transportMountNonce = attribution.mountToken,
                                videoTransformStuckAtStartup = hasStartupTransformStuckEvidence(attribution.mountToken),
                            )
                        }
                        PlayerErrorMountAttribution.Unattributed -> {
                            if (!exitRequested && mountedTransportNonce != null) {
                                viewModel.onPlayerError(
                                    error,
                                    servicePlayer = player,
                                    transportMountNonce = null,
                                    videoTransformStuckAtStartup = hasStartupTransformStuckEvidence(
                                        viewModel.uiState.value.transportMountNonce,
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
                    if (mountToken != viewModel.uiState.value.transportMountNonce) return
                    pictureShown = true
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
            // The buffering-quality adapter hears the in-process player.
            val detachBuffering = viewModel.bufferingQualityAdapter.attach(player)
            onDispose {
                player.removeAnalyticsListener(listener)
                detachBuffering()
            }
        }
    }

    // Player listener → ViewModel. Pushes play/pause state, refreshes the
    // track menu state on track changes, and drives HDMI display-mode
    // switching on video size changes.
    DisposableEffect(
        mediaController,
        state.effectiveFrameRate,
        playWhenReadyReconciliationGate,
    ) {
        val controller = mediaController
        if (controller == null) {
            onDispose { }
        } else {
            val listener = object : Player.Listener {
                private fun currentMountKey(): String? {
                    val live = viewModel.uiState.value
                    return live.sessionId?.let { sessionId ->
                        mountedPlaybackKey(sessionId, live.streamUrl, live.playbackPlan, live.transportMountNonce)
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
                                hasMounted = mountedTransportNonce != null,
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
                    // Audio focus loss and a noisy route are local holds:
                    // nothing is sent to the room.
                    if (!playWhenReady &&
                        (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS ||
                            reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY)
                    ) {
                        party.sample(controller)
                        viewModel.holdRoomPlayback(TvRoomHold.AudioFocus)
                        return
                    }
                    if (!provenance.shouldReconcile) {
                        party.sample(controller)
                        return
                    }
                    // A deliberate MediaSession play/pause: the room decides,
                    // and the player goes back to its room-applied state now.
                    val restore = party.onExternalPlayWhenReady(playWhenReady)
                    if (controller.playWhenReady != restore &&
                        playWhenReadyReconciliationGate.requestProgrammaticChange(restore)
                    ) {
                        controller.playWhenReady = restore
                    }
                    // Sample only after the restore (the controller masks it
                    // at once), so a report never carries the outside change.
                    party.sample(controller)
                }

                override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) {
                    if (playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE) {
                        currentMountKey()?.let(postResumeStallDetector::onPauseOrSuppression)
                    }
                    watchParty?.sample(controller)
                }

                override fun onPositionDiscontinuity(
                    oldPosition: Player.PositionInfo,
                    newPosition: Player.PositionInfo,
                    reason: Int,
                ) {
                    if (watchParty == null && reason == Player.DISCONTINUITY_REASON_SEEK &&
                        oldPosition.mediaItemIndex == newPosition.mediaItemIndex && issuedSeeks.isExternal(newPosition.positionMs)
                    ) {
                        val target = viewModel.roomSourcePositionForPlayer(newPosition.positionMs)
                        if (target != null) devices.transport(viewModel.uiState.value.sessionId, "seek", target)
                    }
                    val party = watchParty ?: return
                    // A seek this screen did not issue (notification, headset,
                    // MediaSession seek back/forward, any other controller).
                    // Mounts replace the item and never arrive as a seek.
                    if (reason == Player.DISCONTINUITY_REASON_SEEK &&
                        oldPosition.mediaItemIndex == newPosition.mediaItemIndex
                    ) {
                        // The session passes these on as the player gave them:
                        // they are the stream's, unlike its getters.
                        party.onSeekDiscontinuity(oldPosition.positionMs, newPosition.positionMs)
                    }
                    // Restoring an outside seek marks it pending before the
                    // room can observe the unaccepted target.
                    party.sample(controller)
                }

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    watchParty?.sample(controller)
                    viewModel.onPlayingChanged(isPlaying)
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
                    // Readiness is evaluated on every signal that can mean
                    // playable media, not only on the sampling tick.
                    watchParty?.sample(controller)
                    // Buffering during normal playback flips the centered
                    // spinner. This complements the lifecycle's Reconnecting
                    // state which the player can't observe (server-outage
                    // probe loop runs out-of-band).
                    viewModel.onBufferingChanged(playbackState == Player.STATE_BUFFERING)
                    // F2 fallback: if the stream ends without a credits marker
                    // having fired the trigger, auto-advance / prompt now.
                    // A deliberate exit also stops the controller, which can
                    // report STATE_ENDED before navigation completes; ignore
                    // that teardown signal so the Up-Next surface does not
                    // briefly flash over the leaving player. Play on a player
                    // with nothing queued also ends at once.
                    if (playbackState == Player.STATE_ENDED && !exitRequested && controller.mediaItemCount > 0) {
                        viewModel.onApproachingEnd(videoEnded = true, servicePlayer = sessionPlayer)
                    }
                }
                override fun onTracksChanged(tracks: Tracks) {
                    val audio = extractTrackEntries(tracks, C.TRACK_TYPE_AUDIO)
                    val subtitle = extractTrackEntries(tracks, C.TRACK_TYPE_TEXT)
                    val video = extractTrackEntries(tracks, C.TRACK_TYPE_VIDEO)
                    // Quality is a server-transcode ladder built by the VM at
                    // session load (tvOS parity), not the adaptive variants.
                    viewModel.onTracksChanged(audio, subtitle, video)
                    // Read the live tracks, not the event's: a callback queued
                    // before a remount still describes the outgoing item.
                    if (controller.currentTracks.groups.any { it.type == C.TRACK_TYPE_TEXT && it.isSelected }) {
                        viewModel.onMountedSubtitleSelected()
                    }
                }
                override fun onVideoSizeChanged(videoSize: VideoSize) {
                    // MediaController doesn't expose ExoPlayer's `videoFormat`
                    // accessor, so read the frame rate off the currently
                    // selected video track in `currentTracks`. That's the
                    // same signal — `Format.frameRate` flows through both.
                    val mediaFrameRate = controller.currentTracks.groups
                        .firstOrNull { it.type == C.TRACK_TYPE_VIDEO && it.isSelected }
                        ?.let { g ->
                            val mg = g.mediaTrackGroup
                            if (mg.length > 0) mg.getFormat(0).frameRate else 0f
                        } ?: 0f
                    val frameRate = mediaFrameRate
                        .takeIf { it.isFinite() && it > 0f }
                        ?: state.effectiveFrameRate
                        ?: 0f
                    if (videoSize.width > 0 && videoSize.height > 0) {
                        pictureInPictureVideoWidth = videoSize.width
                        pictureInPictureVideoHeight = videoSize.height
                        // Gated like Apple TV's "Match Content" (default off):
                        // the HDMI mode switch black-screens briefly, so it is
                        // the viewer's choice (QA 2026-07-08).
                        if (viewModel.matchContentFrameRate.value) {
                            hdrDisplayController.applyForMedia(
                                videoWidth = videoSize.width,
                                videoHeight = videoSize.height,
                                frameRateHz = frameRate,
                            )
                        }
                    }
                }
            }
            controller.addListener(listener)
            onDispose { controller.removeListener(listener) }
        }
    }

    LaunchedEffect(
        mediaController,
        state.sessionId,
        state.streamUrl,
        state.playMethod,
        state.playbackPlan?.decisionTrace?.size,
        state.transportMountNonce,
    ) {
        val controller = mediaController ?: return@LaunchedEffect
        val stream = activePlayerHolder.player.value ?: return@LaunchedEffect
        val sessionId = state.sessionId ?: return@LaunchedEffect
        val streamUrl = state.streamUrl ?: return@LaunchedEffect
        val sessionKey = mountedPlaybackKey(sessionId, streamUrl, state.playbackPlan, state.transportMountNonce)
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            postResumeStallDetector.onSamplingStarted(sessionKey)
            while (isActive) {
                val decoderCounters = (sessionPlayer as? androidx.media3.exoplayer.ExoPlayer)
                    ?.updatedVideoDecoderCounters()
                // Buffered-position growth is the adapter's evidence that data
                // is still arriving.
                viewModel.bufferingQualityAdapter.sampleBuffer(
                    SystemClock.elapsedRealtime(),
                    stream.bufferedPosition.coerceAtLeast(0L),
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
                if (reason != null) {
                    if (
                        viewModel.bufferingQualityAdapter.ownsStartupStall(
                            reason = reason,
                            nowMs = SystemClock.elapsedRealtime(),
                            controllerEnabled = viewModel.bufferingQualityEnabled,
                        )
                    ) {
                        // A slow plan that is still receiving data belongs to
                        // the buffering-quality controller, and one in an
                        // outage to the reconnect path: no same-plan reopen
                        // and no failure replan, and the loop keeps sampling.
                        Log.i(
                            TAG,
                            "startup_stall owned_by=${if (viewModel.bufferingQualityAdapter.transportTroubleActive) "outage" else "buffering_quality"} " +
                                "classification=${reason.classification} " +
                                "stalled_for_ms=${reason.stalledForMs}",
                        )
                        startupStallDetector.onStallHandedOff(SystemClock.elapsedRealtime())
                    } else {
                        Log.i(TAG, "Startup stall fallback: $reason")
                        viewModel.onUnsupportedPlayback(reason, state.transportMountNonce, sessionPlayer)
                        return@repeatOnLifecycle
                    }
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
                        // A local recovery action, never a room seek.
                        issuedSeeks.note(target)
                        watchParty?.recordIssuedSeek(target)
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
                        watchParty?.recordIssuedSeek(position)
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
                    is PostResumeVideoStallDetector.Signal.Failed -> {
                        viewModel.onRuntimeCorrection(
                            "runtime_correction_failed",
                            recovery.correctionId,
                            "bounded_recovery_exhausted",
                        )
                        // Tell the viewer too. This signal fires once and never
                        // again, so a frozen picture with running audio would
                        // otherwise sit there indefinitely, recorded in
                        // telemetry and invisible on screen.
                        viewModel.onPlaybackRecoveryExhausted()
                    }
                    null -> Unit
                }
                delay(1_000)
            }
        }
    }

    // Prepare the player when a stream URL becomes available. Keyed on the
    // plan's media mount key rather than the whole plan, so a plan applied in
    // place (same transport, another subtitle) keeps the mounted item.
    val mediaMountKey = remember(state.playbackPlan) { state.playbackPlan?.mediaMountKey() }
    LaunchedEffect(
        videoBackend,
        state.sessionId,
        state.streamUrl,
        state.playMethod,
        mediaMountKey,
        state.delivery,
        state.startPosition,
        state.transportMountNonce,
    ) {
        if (exitRequested) return@LaunchedEffect
        val backend = videoBackend ?: return@LaunchedEffect
        val url = state.streamUrl ?: return@LaunchedEffect
        val method = state.playMethod ?: return@LaunchedEffect
        val plan = state.playbackPlan
        val delivery = plan?.delivery ?: state.delivery
        val mediaSpec = VideoPlayerMediaSpec(
            contentId = state.contentId,
            mountToken = state.transportMountNonce,
            streamUrl = url,
            playMethod = method,
            delivery = delivery,
            serverUrl = state.serverUrl,
            container = state.container,
            subtitles = subtitlesForVideoMediaMount(
                subtitles = state.subtitleUrls,
                playbackPlan = plan,
                subtitleIdentity = state.pendingSubtitleIdentity
                    ?: state.committedSubtitleIdentity,
                preferMuxedTracks = true,
            ),
            title = state.title.ifBlank { null },
            artworkUrl = state.artworkUrl,
            startPositionSeconds = state.startPosition,
            timelineOffsetSeconds = plan?.timeline?.timelineOffsetSeconds ?: 0.0,
            durationSeconds = viewModel.uiState.value.duration.takeIf { it > 0.0 }
                ?: if (plan == null) {
                    mediaController?.duration
                        ?.takeIf { it > 0L }
                        ?.div(1000.0)
                } else {
                    null
                }
                ?: 0.0,
            audioPassthroughCodecs = plan.validatedPassthroughCodecs(),
            requestHeaders = state.requestHeaders,
            authorizedMediaOriginSessionId = state.authorizedMediaOriginSessionId,
            expectedDynamicRange = plan?.source?.hdrFormat,
            expectedColorRange = plan.validatedColorRangeFallback(),
            transformations = plan?.executableMedia3ClientTransformations().orEmpty(),
            runtimeCorrections = plan?.runtimeCorrections.orEmpty(),
            activeClaims = plan?.activeOriginalHttpClaims().orEmpty(),
            // Watch Party playback stays on the saved address, but on a Direct-only device.
            allowsLocalRoute = streamMayTakeLocalRoute(inWatchParty = !roomId.isNullOrBlank(), plan),
            plannedBitrateBps = plannedProgressiveBitrateBps(plan, delivery),
        )
        state.sessionId?.let { sessionId ->
            PlaybackRuntimeCorrectionMetrics.reset()
            dvSanitizerReported = false
            startupStallDetector.onMounted(
                sessionKey = mountedPlaybackKey(sessionId, url, plan, state.transportMountNonce),
                playMethod = method,
                startPositionMs = mediaSpec.startPositionMs,
                nowMs = SystemClock.elapsedRealtime(),
                clientTransformations = mediaSpec.transformations,
            )
            postResumeStallDetector.onMounted(
                mountedPlaybackKey(sessionId, url, plan, state.transportMountNonce),
            )
        }
        backend.mount(mediaSpec, playWhenReady = remoteEngine.plays())
        mountedTransportNonce = state.transportMountNonce
        viewModel.onTransportMountApplied(state.transportMountNonce)
        viewModel.onSubtitleCuesMounted(state.subtitleCueRevisions)
    }

    // Subtitle refresh (search download / AI completion): Media3 cannot add
    // SubtitleConfigurations to a live item, so rebuild the SAME MediaItem —
    // identical stream URL + playback session — with the merged sidecar list
    // and resume at the captured position. Keyed on the refresh nonce so the
    // initial prepare effect above remains the only session-start path.
    LaunchedEffect(videoBackend, state.subtitleRefreshNonce) {
        if (exitRequested) return@LaunchedEffect
        if (state.subtitleRefreshNonce == 0 || viewModel.uiState.value.error == TvPlayerErrors.DAMAGED_VIDEO) return@LaunchedEffect
        val backend = videoBackend ?: return@LaunchedEffect
        val url = state.streamUrl ?: return@LaunchedEffect
        val method = state.playMethod ?: return@LaunchedEffect
        val plan = state.playbackPlan
        val delivery = plan?.delivery ?: state.delivery
        val mediaSpec = VideoPlayerMediaSpec(
            contentId = state.contentId,
            mountToken = state.transportMountNonce,
            streamUrl = url,
            playMethod = method,
            delivery = delivery,
            serverUrl = state.serverUrl,
            container = state.container,
            subtitles = subtitlesForVideoMediaMount(
                subtitles = state.subtitleUrls,
                playbackPlan = plan,
                subtitleIdentity = state.pendingSubtitleIdentity
                    ?: state.committedSubtitleIdentity,
                preferMuxedTracks = true,
            ),
            title = state.title.ifBlank { null },
            artworkUrl = state.artworkUrl,
            startPositionSeconds = state.startPosition,
            timelineOffsetSeconds = plan?.timeline?.timelineOffsetSeconds ?: 0.0,
            durationSeconds = viewModel.uiState.value.duration.takeIf { it > 0.0 }
                ?: if (plan == null) {
                    mediaController?.duration
                        ?.takeIf { it > 0L }
                        ?.div(1000.0)
                } else {
                    null
                }
                ?: 0.0,
            audioPassthroughCodecs = plan.validatedPassthroughCodecs(),
            requestHeaders = state.requestHeaders,
            authorizedMediaOriginSessionId = state.authorizedMediaOriginSessionId,
            expectedDynamicRange = plan?.source?.hdrFormat,
            expectedColorRange = plan.validatedColorRangeFallback(),
            transformations = plan?.executableMedia3ClientTransformations().orEmpty(),
            runtimeCorrections = plan?.runtimeCorrections.orEmpty(),
            activeClaims = plan?.activeOriginalHttpClaims().orEmpty(),
            // Watch Party playback stays on the saved address, but on a Direct-only device.
            allowsLocalRoute = streamMayTakeLocalRoute(inWatchParty = !roomId.isNullOrBlank(), plan),
            plannedBitrateBps = plannedProgressiveBitrateBps(plan, delivery),
        )
        // The same plan, remounted: its coming wait is a reload, not a stall.
        viewModel.bufferingQualityAdapter.markReload()
        backend.refresh(mediaSpec)
        viewModel.onSubtitleMediaRefreshed()
        viewModel.onSubtitleCuesMounted(state.subtitleCueRevisions)
    }

    TvPlayerCommandEffects(
        issuedSeeks = issuedSeeks,
        videoBackend = videoBackend,
        mediaController = mediaController,
        sessionId = state.sessionId,
        lifecycleOwner = lifecycleOwner,
        viewModel = viewModel,
        watchParty = watchParty,
        isPaused = state.isPaused,
        playWhenReadyReconciliationGate = playWhenReadyReconciliationGate,
        plays = remoteEngine::plays,
        playbackSpeed = playbackSpeed,
        decodedAudioPresetsApplied = decodedAudioForSpeed && presetsDecodedAudioForSpeed,
    )

    // Apply user subtitle styling whenever the PlayerView mounts or the
    // appearance flow emits a new value. Mirrors the phone PlayerScreen.
    // forced styling from the ACTIVE track's codec, so an ASS<->SRT switch
    // must re-evaluate (else SRT keeps ass-override=no, or force clobbers
    // authored ASS).
    LaunchedEffect(
        playerViewRef,
        subtitleAppearance,
        subtitleBrightness,
        sessionPlayer,
        state.videoFillMode,
        state.subtitleTracks.firstOrNull { it.isSelected }?.index,
        state.playbackPlan?.source?.letterboxTopFraction,
        state.playbackPlan?.source?.letterboxBottomFraction,
    ) {
        val pv = playerViewRef ?: return@LaunchedEffect
        subtitleManager.letterbox = LetterboxInsets(
            topFraction = (state.playbackPlan?.source?.letterboxTopFraction ?: 0.0).toFloat(),
            bottomFraction = (state.playbackPlan?.source?.letterboxBottomFraction ?: 0.0).toFloat(),
        )
        subtitleManager.titleSafeFraction = 0.05f
        subtitleManager.applyAppearance(pv, subtitleAppearance, subtitleBrightness)
    }

    LaunchedEffect(viewModel, subtitleManager) {
        viewModel.liveSubtitleState.liveCueTracks().collect { subtitleManager.coveringTrack = it }
    }
    LaunchedEffect(subtitleManager, isInPictureInPictureMode) {
        subtitleManager.freePositionEnabled = !isInPictureInPictureMode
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

    // While the controls are up the cue rises above them (they reach ~207dp
    // up the screen) instead of landing on the title and scrubber; while a
    // player menu is open the cue is hidden, so nothing reads through it or
    // peeks past the menu's edge.
    val subtitleDensity = androidx.compose.ui.platform.LocalDensity.current
    val controlsCoverCues = state.showControls && !state.hudOpen && !state.showNextUp && !movingSubtitles
    val cueReachPx = if (controlsCoverCues) with(subtitleDensity) { 216.dp.roundToPx() } else 0
    val latestCueReachPx by rememberUpdatedState(cueReachPx)
    val hideCues = state.hudOpen
    LaunchedEffect(playerViewRef, cueReachPx, hideCues) {
        val playerView = playerViewRef ?: return@LaunchedEffect
        val subtitleView = playerView.subtitleView ?: return@LaunchedEffect
        subtitleManager.setCuesVisible(playerView, !hideCues)
        liftSubtitlesClearOfControls(subtitleManager, subtitleView, cueReachPx)
    }
    // The subtitle manager resizes and moves the canvas on its own (video
    // size, aspect, letterbox), and attaches a new ASS overlay for a new
    // player, so re-lift after each layout too.
    DisposableEffect(playerViewRef) {
        val subtitleView = playerViewRef?.subtitleView ?: return@DisposableEffect onDispose { }
        val listener = android.view.View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            subtitleView.post { liftSubtitlesClearOfControls(subtitleManager, subtitleView, latestCueReachPx) }
        }
        subtitleView.addOnLayoutChangeListener(listener)
        onDispose { subtitleView.removeOnLayoutChangeListener(listener) }
    }

    // The video branch of the player's `when` below — the only state in which
    // the PlayerView is mounted and video-scoped overlays should draw.
    val videoActive = state.streamUrl != null && state.error == null

    LaunchedEffect(
        context,
        mediaController,
        state.streamUrl,
        state.isLoading,
        state.error,
        state.isPlaying,
        state.isPaused,
        pictureInPictureVideoWidth,
        pictureInPictureVideoHeight,
        pictureInPictureSourceRect,
    ) {
        pictureInPictureCoordinator.updatePlaybackState(
            activity = context as? Activity,
            surface = SiloPictureInPictureSurface.Tv,
            state = SiloPictureInPicturePlaybackState(
                enabled = false,
                videoActive = videoActive,
                isPlaying = state.isPlaying && !state.isPaused,
                videoWidth = pictureInPictureVideoWidth,
                videoHeight = pictureInPictureVideoHeight,
                sourceRectHint = pictureInPictureSourceRect,
            ),
        )
    }

    DisposableEffect(context) {
        onDispose {
            pictureInPictureCoordinator.clearPlaybackState(context as? Activity, SiloPictureInPictureSurface.Tv)
        }
    }

    // Ensure the outer Box owns focus when the overlay is hidden so the first
    // remote key press can reach onPreviewKeyEvent. Not under an error screen,
    // which takes focus for its first button.
    LaunchedEffect(state.showControls, showingError) {
        if (!state.showControls && !showingError) {
            // The outer Box must own focus while the overlay is hidden or the
            // first remote press never reaches onPreviewKeyEvent — the viewer
            // presses once, nothing happens, and presses again.
            requestFocusUntilObserved(
                maxAttempts = TvContentInitialFocusMaxAttempts,
                awaitAttempt = { withFrameNanos { } },
                requestFocus = rootFocus::requestFocus,
                isFocused = { playerRootHasFocus },
            )
        }
    }
    // Auto-hide the Compose overlay after CONTROLS_AUTO_HIDE_MS.
    LaunchedEffect(
        state.showControls,
        state.controlsVisibilityNonce,
        state.isPaused,
        state.hudOpen,
        state.isScrubbing,
        state.showNextUp,
        state.awaitingFirstFrame,
    ) {
        // Never auto-hide mid-scrub: hiding the scrubber would tear down the
        // in-flight preview under the user. The timer re-arms once the scrub
        // commits or cancels (isScrubbing flips back to false).
        //
        // Up Next counts down for longer than this timer, and it is a
        // focus-owning surface: letting the timer fire under it hides the
        // controls and pulls focus to the root, off the primary action.
        //
        // The controls first appear with the item's first frame, so the timer
        // starts there; a slow first load would otherwise use it up unseen.
        if (state.showControls && !state.isPaused && !state.hudOpen &&
            !state.isScrubbing && !state.showNextUp && !state.awaitingFirstFrame
        ) {
            delay(CONTROLS_AUTO_HIDE_MS)
            viewModel.setControlsVisible(false)
        }
    }

    // True Black Bars (silo-android#475): once the picture is up, clear the
    // player to transparent instead of painting it black, so anything not drawn
    // over (the bars, Up Next, an error) shows the output's own black. Clearing,
    // not just skipping the plate, also wipes the window's theme background and
    // stale pixels nothing else repaints, such as the HUD after it hides. The
    // plate stays until the first frame, and while Navigation fades the
    // screen: the fade draws it into a layer, where clearing would let the
    // other screen show through.
    val clearBars = trueBlackBars && pictureShown && navigationSettled

    Box(
        modifier = Modifier
            .fillMaxSize()
            .then(
                if (clearBars) {
                    Modifier.drawBehind { drawRect(Color.Transparent, blendMode = BlendMode.Clear) }
                } else {
                    Modifier.background(Color.Black)
                },
            )
            .onGloballyPositioned { playerRootBounds = it.videoViewportBounds() }
            .tvPlayerRootFocusTarget(rootFocus, showingError) { playerRootHasFocus = it }
            .onPreviewKeyEvent { event ->
                if (tvPlayerRootKeyRevealsControls(
                        keyCode = event.nativeKeyEvent.keyCode,
                        action = event.nativeKeyEvent.action,
                        showControls = state.showControls,
                        showingError = showingError,
                    )
                ) {
                    viewModel.setControlsVisible(true)
                }
                false
            },
    ) {
        when {
            state.error != null -> TvPlayerErrorScreen(
                player = sessionPlayer,
                ownMountInstanceId = videoBackend?.activeMountInstanceId,
                message = tvPlayerErrorText(state.error!!, state.errorRes),
                // Server-unreachable: Retry re-probes then reloads, and Try Anyway
                // bypasses the gate (issue #33). Other errors keep the plain retry,
                // unless trying again cannot help.
                onRetry = when {
                    state.serverUnreachable -> viewModel::retryServerReachability
                    state.error == state.finalError || state.error == TvPlayerErrors.DAMAGED_VIDEO -> null
                    else -> viewModel::retry
                },
                onGoBack = leavePlayerOnTv,
                onOpenPartyPanel = if (watchParty != null) ({ showPartyPanel = true }) else null,
                // Silo rule 5: the Direct-unavailable stop offers the one-tap switch beside Retry.
                secondaryActionLabel = when {
                    state.serverUnreachable -> stringResource(CommonR.string.player_tryAnyway)
                    state.error == state.directUnavailableStop -> stringResource(CommonR.string.player_error_switchToAutomatic)
                    else -> null
                },
                onSecondaryAction = when {
                    state.serverUnreachable -> viewModel::playIgnoringServerReachability
                    state.error == state.directUnavailableStop -> viewModel::switchToAutomatic
                    else -> null
                },
                focusRequester = errorFocus,
                hasFocus = { errorHasFocus },
                onHasFocusChange = { errorHasFocus = it },
            )
            state.streamUrl != null -> {
                val controller = mediaController
                if (controller != null) {
                    key(surfaceRecoveryGeneration) {
                        AndroidView(
                            modifier = Modifier
                                .fillMaxSize()
                                .videoPlayerViewport(
                                    nextUpVideoBounds.takeIf { state.showNextUp && !isInPictureInPictureMode },
                                    playerRootBounds,
                                )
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
                            factory = { ctx ->
                                val parent = FrameLayout(ctx)
                                (LayoutInflater.from(ctx).inflate(
                                    R.layout.tv_player_view,
                                    parent,
                                    false,
                                ) as PlayerView).apply {
                                    useController = false
                                    // Cover Media3's item reset with the outgoing
                                    // frame until the in-place successor renders.
                                    setKeepContentOnPlayerReset(true)
                                    isFocusable = false
                                    isFocusableInTouchMode = false
                                    descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                                    // Buffering is surfaced by our own "Buffering"
                                    // capsule, not PlayerView's centered spinner.
                                    // Enabling both draws two indicators at once.
                                    setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
                                    // Capture the inflated view so the subtitle
                                    // appearance LaunchedEffect can target it.
                                    playerViewRef = this
                                }
                            },
                            update = { view ->
                                // Bind the surface to the real session player (re-binds
                                // when sessionPlayer changes on engine swap); transport
                                // still flows through the MediaController.
                                view.player = sessionPlayer
                                applyPlayerViewVideoFillMode(view, if (state.showNextUp) VideoFillMode.Fit else state.videoFillMode)
                                subtitleManager.syncSubtitleVideoBounds(view)
                            },
                            onRelease = { view ->
                                view.player = null
                                if (playerViewRef === view) playerViewRef = null
                            },
                        )
                    }
                }

                if (!isInPictureInPictureMode && !hideCues) videoBackend?.let { SubtitleFontsNotice(it, cueReachPx) }

                if (movingSubtitles) TvSubtitleMoveMode(subtitleManager, viewModel.subtitlePosition)

                // The first load shows only the spinner; the controls arrive
                // with the item's first frame. A player menu opens above the
                // timeline, so the controls stay under it, out of focus; only
                // Info, at the top of the screen, hides them.
                if (!isInPictureInPictureMode && !movingSubtitles && state.showControls && cleanSeekRate == 0 &&
                    !state.showNextUp && !state.awaitingFirstFrame
                ) {
                    // In a room, transport authority gates what the local
                    // member may drive: a guest who can't seek gets a disabled
                    // scrubber + skip; play/pause only under guest_play_pause.
                    // (canSeekInRoom / canPlayPauseInRoom are computed above.)
                    val bufferedAheadSec = (
                        (mediaController?.bufferedPosition ?: 0L) -
                            (mediaController?.currentPosition ?: 0L)
                    ).coerceAtLeast(0L) / 1000.0
                    if (watchParty == null && !state.hudOpen && state.sessionId != null) {
                        RemoteControls(
                            devices, state.sessionId, Modifier.align(Alignment.TopEnd).padding(24.dp),
                        )
                    }
                    TvPlayerClockScope(viewModel, roomPendingSeekSeconds) { clock ->
                    TvPlayerIdleOverlay(
                        title = state.title,
                        eyebrow = tvPlayerEyebrow(state),
                        menus = playerMenus,
                        openMenu = hudMenu.takeIf { state.hudOpen },
                        playbackDetail = playbackDetail,
                        onOpenMenu = { menu -> openPlayerMenu(menu) },
                        onTransportFocusChanged = { focused -> transportRowHasFocus = focused },
                        positionSec = clock.position,
                        durationSec = clock.duration,
                        isPaused = state.isPaused,
                        isScrubbing = state.isScrubbing,
                        scrubPreviewSec = state.scrubPreviewSec,
                        scrubThumbnail = trickplayThumbnail,
                        bufferedAheadSec = bufferedAheadSec,
                        chapters = state.chapters,
                        markers = state.markerTimeline,
                        // In a room, skip/scrub/seek are routed through the
                        // controller (transport_request → server → broadcast
                        // command → engine applies the seek locally). Solo
                        // playback seeks the MediaController directly.
                        transportEnabled = canSeekInRoom,
                        // A local hold (audio focus, sleep timer) is the
                        // viewer's own to clear, whatever the room policy.
                        playPauseEnabled = canPlayPauseInRoom || viewModel.isRoomHeld,
                        skipBackSeconds = seekIntervals.backSeconds,
                        skipForwardSeconds = seekIntervals.forwardSeconds,
                        canToggleAfterCommit = watchParty == null,
                        playbackSpeed = if (watchParty != null) 1.0 else playbackSpeed,
                        onSkipBack = { overlaySkip(-1) },
                        onSkipForward = { overlaySkip(1) },
                        onBeginScrub = {
                            // In a room the scrub starts from a pending seek's
                            // target, where the overlay already shows the playhead.
                            viewModel.beginScrub(
                                watchParty?.playback?.relativeSeekOrigin(viewModel.uiState.value.position),
                            )
                        },
                        onUpdateScrub = { sec -> viewModel.updateScrubPreview(sec) },
                        onCommitScrub = {
                            val targetSec = viewModel.commitScrub()
                            if (!canSeekInRoom) return@TvPlayerIdleOverlay
                            if (watchParty != null) {
                                watchParty.seek(targetSec)
                            } else {
                                // seekImmediate pre-writes position so a scrub
                                // committed into the credits region isn't mistaken
                                // for natural playback crossing the Up Next point.
                                if (!devices.transport(viewModel.uiState.value.sessionId, "seek", targetSec)) viewModel.seekImmediate(targetSec)
                            }
                            viewModel.setControlsVisible(true)
                        },
                        onCancelScrub = { viewModel.cancelScrub() },
                        focusRequest = idleOverlayFocusRequest,
                        onPlayPause = {
                            viewModel.togglePlayback(devices, watchParty)
                            viewModel.setControlsVisible(true)
                        },
                        // Only offered when there is something to advance to;
                        // the view model owns that predicate so the manual
                        // control and the automatic trigger cannot disagree.
                        onUpNext = if (viewModel.canShowNextUpNow()) {
                            { viewModel.onUserRequestedNextUp() }
                        } else {
                            null
                        },
                        onClose = {
                            if (watchParty != null) showPartyPanel = true else leavePlayerOnTv()
                        },
                    )
                    }
                }

                if (!isInPictureInPictureMode && state.hudOpen) {
                    // The open menu above the timeline, or Info at the top,
                    // with no scrim, so the picture stays watchable. The HUD
                    // fills the screen and places itself; mirrors tvOS
                    // TVPlayerInfoHUD.
                    Box(modifier = Modifier.fillMaxSize()) {
                        TvPlayerClockScope(viewModel, roomPendingSeekSeconds) { clock ->
                        TvPlayerHud(
                            menu = hudMenu,
                            playbackDetail = playbackDetail,
                            onPlaybackDetailChange = { playbackDetail = it },
                            title = state.title,
                            seriesTitle = state.seriesTitle,
                            year = state.year,
                            overview = state.overview,
                            positionSec = clock.position,
                            durationSec = clock.duration,
                            seasonNumber = state.seasonNumber,
                            episodeNumber = state.episodeNumber,
                            episodeLabels = state.episodeLabels,
                            airDate = state.episodeAirDate,
                            videoQualities = state.videoQualities,
                            videoQualityPreference = state.videoQualityPreference,
                            autoQualityLimited = bufferingAutoLimited,
                            fileVersions = state.fileVersions,
                            selectedFileId = state.selectedFileId ?: state.mediaFileId,
                            onSelectFileVersion = viewModel::onSelectFileVersion,
                            // A Watch Party plays one exact file at 1x.
                            versionAndSpeedControlsVisible = watchParty == null,
                            speedControlsVisible = watchParty == null && !inGroup,
                            subtitlePresentation = subtitlePresentation,
                            secondarySubtitles = buildTvSecondarySubtitleOptions(
                                state = secondarySubtitles,
                                subtitleUrls = state.subtitleUrls,
                                preferredLanguage = state.preferredTextLanguage,
                                resources = labelResources,
                                onSelect = viewModel::selectSecondarySubtitle,
                            ),
                            stats = state.stats,
                            statsContext = PlaybackStatsContext(
                                container = state.container,
                                audioLanguage = trackLanguageDisplayName(
                                    state.playingAudioLanguage(),
                                    LocaleFormat.interfaceLocale(),
                                ),
                                isPlaying = state.isPlaying,
                                isPaused = state.isPaused,
                                hasEnded = state.nextUpVideoEnded,
                                bufferedAheadSeconds = mediaController?.let {
                                    (it.bufferedPosition - it.currentPosition).coerceAtLeast(0L) / 1000.0
                                },
                            ),
                            playbackPlan = state.playbackPlan,
                            desiredAudioOrdinal = state.desiredAudioOrdinal,
                            desiredAudioConfirmed = state.desiredAudioConfirmed,
                            videoFillMode = state.videoFillMode,
                            onSelectAudio = viewModel::selectAudioOption,
                            onSelectVideoQuality = { id ->
                                // Server-transcode quality ladder (tvOS parity):
                                // re-request the session at the chosen rung.
                                switchTvPlaybackQuality(viewModel, watchParty, id)
                            },
                            onVideoFillModeChanged = viewModel::onVideoFillModeChanged,
                            playbackSpeed = if (watchParty != null) 1.0 else playbackSpeed,
                            onPlaybackSpeedChanged = { speed ->
                                // A picker opened before the group formed can outlive its row.
                                if (!devices.state.value.isGrouped(viewModel.uiState.value.sessionId)) {
                                    viewModel.onSetPlaybackSpeed(speed)
                                }
                            },
                            sleepTimerState = sleepTimerState,
                            onStartSleepTimer = viewModel::onStartSleepTimer,
                            onCancelSleepTimer = viewModel::onCancelSleepTimer,
                            introSkipMode = introSkipMode,
                            onIntroSkipModeChanged = viewModel::onSetIntroSkipMode,
                            autoPlayNext = autoPlayNextEnabled,
                            onAutoPlayNextChanged = viewModel::onSetAutoPlayNext,
                            audioDelayMs = audioDelayMs,
                            audioDelayEnabled = audioDelayAvailable,
                            onAudioDelayChanged = viewModel::onAudioDelayChanged,
                            subtitleDelayMs = subtitleDelayMs,
                            subtitleDelayEnabled =
                                subtitlePresentation.committedIdentity !is SubtitleIdentity.ServerBurnIn,
                            onSubtitleDelayChanged = viewModel::onSubtitleDelayChanged,
                            subtitleAppearance = subtitleAppearance,
                            onEditSubtitleAppearance = viewModel::onEditSubtitleAppearance,
                            subtitlePosition = if (subtitlesCanMove) {
                                TvHudSubtitlePosition(
                                    placement = subtitlePlacement,
                                    height = remember(subtitlePlacement, state.hudOpen) {
                                        subtitleManager.heightOf(subtitlePlacement, playerViewRef)
                                    },
                                    fixed = subtitlesHaveFixedPlace ||
                                        (subtitlePresentation.committedIdentity is SubtitleIdentity.ServerBurnIn &&
                                            liveSubtitles.track == null),
                                    openHere = subtitleMenuAtPosition,
                                    onMoveOnPicture = ::startMovingSubtitles,
                                    onChange = viewModel.subtitlePosition::move,
                                )
                            } else {
                                null
                            },
                            subtitlesFollowSystemCaptions = subtitlesMatchDevice,
                            subtitleTextOpacitySupported = subtitleTextOpacitySupported,
                            subtitleBrightness = if (subtitleBrightnessSupported) {
                                TvHudSubtitleBrightness(
                                    brightness = storedSubtitleBrightness,
                                    activeRange = subtitleBrightnessRange,
                                    effectivePercent = subtitleBrightness,
                                    deviceOverride = subtitleBrightnessDeviceOverride,
                                    enabled = !subtitlesMatchDevice,
                                    onChange = brightnessState::setBrightness,
                                    onDeviceOverrideChanged = brightnessState::setDeviceOverride,
                                )
                            } else {
                                null
                            },
                            onSubtitlesPaneShown = viewModel::onSubtitlesPaneShown,
                            // The covered subtitle's timing isn't what is on screen.
                            subtitleSync = if (liveSubtitles.track == null) hudSubtitleSync else hudSubtitleSync.copy(timing = null),
                            onSyncSubtitle = viewModel::requestSubtitleSync,
                            onResetSubtitleTiming = viewModel::resetSubtitleTiming,
                            onSearchSubtitles = if (canSearchSubtitles) {
                                {
                                    viewModel.closeHUD()
                                    viewModel.openSubtitleSearchDialog()
                                }
                            } else {
                                null
                            },
                            onTranslateWithAi = if (canMakeSubtitles) {
                                {
                                    viewModel.closeHUD()
                                    viewModel.openAiTranslateDialog()
                                }
                            } else {
                                null
                            },
                            hdrEnabled = hdrEnabled,
                            onHdrEnabledChanged = viewModel::onSetHdrEnabled,
                            dolbyVisionEnabled = dolbyVisionEnabled,
                            onDolbyVisionEnabledChanged = viewModel::onSetDolbyVisionEnabled,
                            dolbyVisionSwitchInFlight = dolbyVisionSwitchInFlight,
                            chapters = state.chapters,
                            onSelectChapter = { idx ->
                                viewModel.onSeekToChapter(idx)?.let { sec ->
                                    if (watchParty != null) {
                                        // A chapter jump is a room seek: the
                                        // host's is sent; anyone else's is
                                        // refused with a notice.
                                        watchParty.seek(sec)
                                    } else {
                                        // Solo: seekImmediate pre-writes position so a
                                        // chapter jump into credits isn't mistaken for
                                        // natural playback crossing the Up Next point.
                                        if (!devices.transport(viewModel.uiState.value.sessionId, "seek", sec)) viewModel.seekImmediate(sec)
                                    }
                                }
                            },
                            chapterThumbnail = viewModel::chapterThumbnail,
                            onDismiss = { viewModel.closeHUD() },
                        )
                        }
                    }
                }

                if (!isInPictureInPictureMode && cleanSeekRate != 0) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(top = 80.dp),
                        contentAlignment = Alignment.TopCenter,
                    ) {
                        TvPlayerClockScope(viewModel, roomPendingSeekSeconds) { clock ->
                            LeftToRight {
                                TvHoldSeekIndicator(
                                    isVisible = true,
                                    rate = cleanSeekRate,
                                    previewTimeSec = cleanSeekPreviewSec,
                                    durationSec = clock.duration,
                                    thumbnail = trickplayThumbnail,
                                )
                            }
                        }
                    }
                }

                // Transient skip feedback, for both the hidden-controls D-pad
                // skip and the transport/remote skip that reveals the overlay.
                // Suppressed while the HUD or Up Next own the screen (they
                // provide their own position feedback) and in PiP.
                //
                // ONE render site across both cases on purpose: a reveal-path
                // skip sets the chip and flips showControls in the same handler,
                // and splitting these would tear down one AnimatedVisibility and
                // fade in another mid-transition.
                if (!isInPictureInPictureMode && cleanSeekRate == 0 &&
                    !state.hudOpen && !state.showNextUp
                ) {
                    // Controls hidden: align the transient line with the REAL
                    // scrubber track inside the idle overlay, which stacks
                    // (bottom-up): 26dp inset + 44dp transport + 16dp gap +
                    // 18dp clock row + 8dp gap = 112dp to the 28dp bar box, whose
                    // track is centred in it — ~126dp — less half the chip's own
                    // 4dp track.
                    //
                    // Controls visible: the live scrubber already reports
                    // position, so the chip drops its own track and rises above
                    // the title block (~207dp). Centred, so it clears the
                    // left-aligned title at any title width.
                    // Horizontal 48dp matches the track width in both cases.
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(
                                start = TvPlayerChrome.SideInset,
                                end = TvPlayerChrome.SideInset,
                                bottom = if (state.showControls) 226.dp else 124.dp,
                            ),
                        contentAlignment = Alignment.BottomCenter,
                    ) {
                        LeftToRight {
                            TvSkipSeekIndicator(
                                feedback = skipSeekFeedback,
                                showTrack = !state.showControls,
                            )
                        }
                    }
                }

                if (!isInPictureInPictureMode && state.showSubtitleSearchDialog) {
                    TvSubtitleSearchDialog(
                        state = subtitleSearch,
                        preferredLanguage = state.preferredTextLanguage,
                        onLanguageChanged = viewModel::setSubtitleSearchLanguage,
                        onSearch = viewModel::searchSubtitles,
                        onDownload = viewModel::downloadSubtitle,
                        onDismiss = viewModel::closeSubtitleSearchDialog,
                    )
                }

                if (!isInPictureInPictureMode && state.showAiTranslateDialog) {
                    // Translate sources = the session's sidecar subtitle list,
                    // filtered with mobile/web parity (isTranslatableSource):
                    // embedded → any non-bitmap codec (ffmpeg-extractable);
                    // external/downloaded → only server-parseable text formats
                    // (external ASS is rejected by the server). source_index for
                    // the server is PlayerSubtitleInfo.index (the session's
                    // combined subtitle index).
                    val translatableSubtitleSources = remember(state.subtitleUrls) {
                        state.subtitleUrls.filter { isTranslatableSource(it) }
                    }
                    TvAiTranslateDialog(
                        aiState = aiTranslate,
                        subtitleSources = translatableSubtitleSources,
                        audioSources = state.audioTracks,
                        preferredLanguage = state.preferredTextLanguage,
                        onSubmit = viewModel::submitAiTranslate,
                        onCancelJob = viewModel::cancelAiTranslateJob,
                        onClearError = viewModel::clearAiTranslateError,
                        onDismiss = viewModel::closeAiTranslateDialog,
                    )
                }
            }
            // Black until the first buffer; TvPlayerOverlays draws the spinner.
            state.isLoading -> Unit
        }

        // A screen that joins a group has its picture before the others reach it.
        val cueing = devices.isCueing(remotePlayback?.attempt)
        val showRemoteStart = remoteStart != null && (state.awaitingFirstFrame || cueing) &&
            state.error == null && !staleCastLaunch && !isInPictureInPictureMode
        if (showRemoteStart && remoteStart != null) {
            // A later episode in this player must never reuse the initial launch title.
            val initial = state.contentId == contentId
            TvRemotePlaybackTransition(
                remoteStart.copy(
                    title = remoteStart.title?.takeIf { initial }
                        ?: state.title.takeIf { !state.isLoading && it.isNotBlank() },
                    isSwitching = !initial || remoteStart.isSwitching,
                ),
                joining = initial && remotePlayback?.joining == true,
            )
        }
        LaunchedEffect(castLaunchId, state.contentId, state.awaitingFirstFrame, state.error) {
            if (!state.awaitingFirstFrame || state.error != null) {
                siloCastReceiver.playerStateChanged(castLaunchId)
            }
        }

        val bufferingPlayerNotice = when (bufferingNoticeKind) {
            BufferingQualityNotice.LOWERED ->
                PlayerNotice(stringResource(CommonR.string.bufferingQuality_lowered), NoticeTone.Info)
            BufferingQualityNotice.CANT_LOWER ->
                PlayerNotice(stringResource(CommonR.string.bufferingQuality_cantLower), NoticeTone.Info)
            null -> null
        }
        TvPlayerOverlays(
            isInPictureInPictureMode = isInPictureInPictureMode,
            // Lifecycle notices (an outage, say) win over buffering ones.
            notice = notice ?: liveSubtitles.notice?.playerNotice() ?: bufferingPlayerNotice,
            bufferingPill = bufferingPill,
            bufferingCountdownRun = bufferingCountdownRun,
            bufferingTimerRunning = bufferingTimerRunning,
            onBufferingLower = viewModel::onBufferingLower,
            onBufferingKeep = viewModel::onBufferingKeep,
            onBufferingRestore = viewModel::onBufferingRestore,
            onBufferingPillFocusChanged = onBufferingPillFocusChanged,
            subtitleSyncNotice = viewModel.subtitleSyncNotice,
            remoteMessage = remoteMessage,
            roomSnapshot = roomSnapshot,
            roomActive = watchParty != null,
            showControls = state.showControls,
            hudOpen = state.hudOpen,
            hudShowsInfo = state.hudOpen && tvPlayerMenuShowsInfo(hudMenu, playbackDetail),
            hudMenuClearance = if (state.hudOpen) tvPlayerMenuTitleClearance(hudMenu, playbackDetail) else 0.dp,
            showNextUp = state.showNextUp,
            nextEpisode = state.nextEpisode,
            nextUpLookup = state.nextUpLookup,
            finishedTitle = state.finishedTitle,
            finishedIsEpisode = state.contentType == "episode",
            shuffle = state.shuffle,
            nextUpVideoEnded = state.nextUpVideoEnded,
            nextUpStartFailure = state.nextUpStartFailure,
            nextUpEarlyEnd = state.nextUpEarlyEnd,
            nextUpCountdownSeconds = state.nextUpCountdownSeconds,
            nextUpCountdownTotalSeconds = state.nextUpCountdownTotalSeconds,
            autoPlayNextEnabled = autoPlayNextEnabled,
            introSkipState = visibleIntroSkipState,
            segmentSkipState = visibleSegmentSkipState,
            segmentSkipKind = manualSkipTarget?.kind,
            onSegmentPromptSelect = { handleSegmentPromptSelect() },
            segmentSkipCountdownRun = segmentSkipCountdownRun,
            segmentSkipTimerRunning = segmentSkipTimerRunning,
            onSkipPillSeek = { direction, hold -> handleSkipPillSeek(direction, hold) },
            onIntroPillFocusChanged = onIntroPillFocusChanged,
            onMarkerPillFocusChanged = onMarkerPillFocusChanged,
            introSkipCountdownRun = introSkipCountdownRun,
            introSkipTimerRunning = introSkipTimerRunning,
            introSkipTotalSeconds = viewModel.introSkipTotalSeconds,
            // The scrubber commits its seek on focus loss, so the prompt must
            // not take focus out from under an active scrub. Nor from the quick
            // subtitle picker: it draws in this window, so the pills still
            // compose while it is open, and a pill that appeared focused then
            // would take the picker's OK.
            introBannerMayTakeFocus = !state.isScrubbing && cleanSeekRate == 0,
            videoActive = videoActive,
            // The session request, the player's own buffering, and an outage
            // the player can't see all wait the same way. An error screen
            // owns the surface, and `fail()` leaves `isBuffering` set.
            loading = !showRemoteStart && state.error == null &&
                (state.isLoading || state.isBuffering || sessionState is SessionState.Reconnecting),
            sleepTimerState = sleepTimerState,
            onPlayNextNow = { viewModel.playNextEpisodeNow() },
            onKeepWatching = viewModel::dismissNextUp,
            onPickAnother = viewModel::pickAnotherShuffle,
            onStopShuffling = {
                // Stop shuffling leaves the player, back to where the shuffle started.
                viewModel.stopShuffling()
                leavePlayerOnTv()
            },
            onToggleAutoPlayNext = { viewModel.onSetAutoPlayNext(!autoPlayNextEnabled) },
            onExitPlayback = { leavePlayerOnTv() },
            onNextUpVideoBoundsChanged = { nextUpVideoBounds = it },
            onIntroPromptSelect = { handleIntroPromptSelect() },
            onDeckItems = state.onDeckItems,
            onPlayOnDeckItem = { item ->
                // Leave like Back (the session finishes and saves its
                // position), then open the pick in a fresh player.
                viewModel.onOnDeckItemChosen()
                exitPlayer(true) { latestOnPlayOnDeckItem(item.contentId, item.type) }
            },
            qualityOfferLabel = lowerQuality?.label?.takeIf { qualityOfferVisible },
        )
        if (watchParty != null) {
            if (state.error == null && !showPartyPanel) {
                WatchPartyOverlay(
                    party = watchParty.playback,
                    room = roomSnapshot,
                    // A new load publishes its content ID before its title. Keep the
                    // previous episode's metadata off the countdown while it loads.
                    title = if (!state.isLoading && state.contentId == roomSnapshot?.selectedContentId) {
                        listOfNotNull(tvPlayerEyebrow(state), state.title.takeIf { it.isNotBlank() }).joinToString(" · ")
                    } else null,
                    playing = state.isPlaying,
                    onGuestBack = { showPartyPanel = true },
                    tv = true,
                )
            }
            TvWatchPartyPlayerOverlays(
                watchParty = watchParty,
                panelOpen = showPartyPanel,
                isInPictureInPictureMode = isInPictureInPictureMode,
                // Closing the panel returns focus where the player holds it.
                playerFocus = if (showingError) errorFocus else rootFocus,
                playerFocused = if (showingError) errorHasFocus else playerRootHasFocus,
                onPanelOpenChange = { showPartyPanel = it },
                exit = stopPlaybackAndExit,
            )
        }
    }
}

/**
 * The position poll and the ViewModel's requests to the player: local audio
 * switches, subtitle mounts, the pause mirror, seeks, and the playback speed.
 *
 * Split out of [TvPlayerScreen] to keep that composable's generated method
 * within ART's JIT limit (see [TvPlayerOverlays]).
 */
@Composable
private fun TvPlayerCommandEffects(
    issuedSeeks: org.siloserver.silo.common.player.watchparty.IssuedSeekTracker,
    videoBackend: VideoPlaybackBackend?,
    mediaController: MediaController?,
    sessionId: String?,
    lifecycleOwner: androidx.lifecycle.LifecycleOwner,
    viewModel: TvPlayerViewModel,
    watchParty: TvWatchPartyScreenController?,
    isPaused: Boolean,
    playWhenReadyReconciliationGate: PlayWhenReadyReconciliationGate,
    /** False while the viewer paused it, or while its Remote group or this device keeps it from playing. */
    plays: () -> Boolean,
    playbackSpeed: Double,
    /** The applied presets ask for decoded audio; see [DecodedAudioRemountEffect]. */
    decodedAudioPresetsApplied: Boolean,
) {
    // Position polling — lifecycle-bounded so it doesn't outlive the screen.
    // Reads the player the backend mounts on, not the MediaController: a mount
    // on the session's ExoPlayer reaches the controller one main-looper hop
    // later, and a tick in that gap reported the previous item's position
    // (issue #715: Up Next replanned the next episode at the old one's credits).
    LaunchedEffect(videoBackend, sessionId, lifecycleOwner) {
        val player = videoBackend?.player ?: return@LaunchedEffect
        val timelineWindow = Timeline.Window()
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (isActive && sessionId != null) {
                viewModel.onPositionChanged(
                    player.currentPosition,
                    player.duration.coerceAtLeast(0L),
                    renderedFrames = player.renderedVideoFrames(),
                )
                // Mounted-transport extent for the VM's native-first seek
                // decision (see TvPlayerViewModel.mountedSeekableSourceRange).
                // A seekable window with a known length can serve any target
                // it spans without a server reanchor.
                if (!player.currentTimeline.isEmpty) {
                    player.currentTimeline.getWindow(
                        player.currentMediaItemIndex,
                        timelineWindow,
                    )
                    viewModel.onPlayerWindowChanged(
                        isSeekable = timelineWindow.isSeekable,
                        windowEndPlayerMs = if (timelineWindow.durationUs != C.TIME_UNSET) {
                            timelineWindow.durationUs / 1000
                        } else {
                            -1L
                        },
                    )
                }
                delay(500)
            }
        }
    }

    // Applies a local audio switch: the track is already in the mounted stream,
    // so it only needs selecting on the player. The ViewModel does not commit
    // on the strength of this call -- AudioTrackManager returns Unit and does
    // nothing silently if the group is gone -- it waits for onTracksChanged to
    // show the target selected.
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

    // The single path from the subtitle transaction adapter to the player.
    // Every request carries the owner that armed it, so the acknowledgement can
    // never be dropped for want of one. Mirrors the seekRequests idiom.
    LaunchedEffect(videoBackend) {
        val backend = videoBackend ?: return@LaunchedEffect
        viewModel.subtitleMountRequests.collect { request ->
            if (!viewModel.canApplySubtitleMount(request)) return@collect
            if (request.owner.identity == SubtitleIdentity.Off || request.trackIndex == -1) {
                if (backend.selectSubtitle(null)) {
                    viewModel.onSubtitleSelectionApplied(request)
                } else {
                    viewModel.onSubtitleSelectionFailed(request)
                }
                return@collect
            }
            val selectedTrack = viewModel.resolveCurrentSubtitleTrack(request)
                ?.toVideoTrackEntry()
            if (selectedTrack != null && backend.selectSubtitle(selectedTrack)) {
                viewModel.onSubtitleSelectionApplied(request)
            } else {
                viewModel.onSubtitleSelectionFailed(request)
            }
        }
    }

    // Remote set_audio_track / set_subtitle_track are latched and resolved in
    // the ViewModel after stable track identities exist. Only the transaction
    // adapter may emit a backend subtitle mount request.

    // Mirror user-intent pause state into the player. Kept separate from the
    // onPlayingChanged listener so a transient buffering stall can't flip the
    // pause icon or cancel the auto-hide timer.
    LaunchedEffect(mediaController, isPaused, playWhenReadyReconciliationGate) {
        val controller = mediaController ?: return@LaunchedEffect
        val desired = plays()
        if (controller.playWhenReady != desired) {
            if (playWhenReadyReconciliationGate.requestProgrammaticChange(desired)) {
                controller.playWhenReady = desired
            }
        }
    }

    // Seeks go to the same player the position poll reads. Through the
    // controller, the session player kept its pre-seek position for a looper
    // hop, and a poll in that gap could publish it.
    LaunchedEffect(videoBackend) {
        val player = videoBackend?.player ?: return@LaunchedEffect
        viewModel.seekRequests.collect { targetSec ->
            val targetMs = (targetSec * 1000).toLong()
            issuedSeeks.note(targetMs)
            watchParty?.recordIssuedSeek(targetMs)
            player.seekTo(targetMs)
        }
    }

    // Seeks from the system's media controls and Assistant are the viewer's: a
    // party asks its room, a Remote group its leader, and otherwise the
    // ViewModel can reach any part of the title, not just the stream that is
    // playing.
    val videoSeekRouter: VideoSeekRouter = koinInject()
    val devices: RemoteDevices = koinInject()
    DisposableEffect(videoSeekRouter, viewModel, watchParty, devices) {
        val handler = object : VideoSeekRouter.Handler {
            override fun seek(titleSeconds: Double): Boolean {
                if (watchParty != null) {
                    watchParty.seek(titleSeconds)
                } else if (!devices.transport(viewModel.uiState.value.sessionId, "seek", titleSeconds)) {
                    viewModel.seekImmediate(titleSeconds)
                }
                return true
            }

            override fun skip(deltaSeconds: Double): Boolean {
                if (watchParty != null) return false
                val live = viewModel.uiState.value
                val target = (devices.relativeSeekOrigin(live.sessionId, live.position) + deltaSeconds)
                    .coerceAtLeast(0.0)
                    .let { if (live.duration > 0.0) it.coerceAtMost(live.duration) else it }
                if (!devices.transport(live.sessionId, "seek", target)) viewModel.onSkipBy(deltaSeconds)
                return true
            }
        }
        videoSeekRouter.register(handler)
        onDispose { videoSeekRouter.unregister(handler) }
    }

    // Apply per-profile playback speed to the MediaController (a Watch Party
    // runs at 1x or the room's correction rate instead).
    TvPlaybackSpeedEffect(mediaController, watchParty != null, viewModel, playbackSpeed)
    DecodedAudioRemountEffect(
        backend = videoBackend,
        presetsApplied = decodedAudioPresetsApplied,
        audioOutput = viewModel.audioOutput,
        remount = viewModel::remountForDecodedAudio,
    )
}

/**
 * Registers this player with the SiloCast receiver for the screen's lifetime.
 *
 * Split out of [TvPlayerScreen] to keep that composable's generated method
 * within ART's JIT limit (see [TvPlayerOverlays]).
 */
@Composable
private fun TvSiloCastPlayerRegistration(
    actions: TvRemoteActions,
    siloCastReceiver: TvSiloCastReceiver,
    viewModel: TvPlayerViewModel,
    contentId: String,
    castLaunchId: String?,
    onStaleCastLaunch: () -> Unit,
    watchParty: TvWatchPartyScreenController?,
    mediaController: MediaController?,
    playbackSpeed: Double,
    subtitleDelayMs: Int,
    hdrEnabled: Boolean,
    subtitleAppearance: SubtitleAppearance,
) {
    val devices: RemoteDevices = koinInject()
    val latestSiloCastPlaybackSpeed by rememberUpdatedState(playbackSpeed)
    val latestSiloCastSubtitleDelayMs by rememberUpdatedState(subtitleDelayMs)
    val latestSiloCastHdrEnabled by rememberUpdatedState(hdrEnabled)
    val latestSiloCastSubtitleAppearance by rememberUpdatedState(subtitleAppearance)
    val latestSiloCastMediaController by rememberUpdatedState(mediaController)
    val castTracks = remember(viewModel) { TvSiloCastTracks() }
    val latestLabelResources by rememberUpdatedState(tvLabelResources())
    DisposableEffect(siloCastReceiver, viewModel, contentId, castLaunchId) {
        // In a Watch Party a phone's transport is one more input: the TV
        // membership's permissions decide, so a host's phone controls the
        // room and a guest's is refused with a notice. Stop ends only this
        // device's engagement. Solo casting is unchanged.
        fun speedLocked() = watchParty != null || devices.state.value.isGrouped(viewModel.uiState.value.sessionId)
        val adapter = TvSiloCastPlayerAdapter(
            play = {
                if (watchParty != null) watchParty.setPlaying(play = true)
                else devices.routeGroupCommand(viewModel.uiState.value.sessionId, "play") ?: run {
                    viewModel.setPausedByViewer(false)
                    latestSiloCastMediaController?.play()
                    true
                }
            },
            pause = {
                if (watchParty != null) watchParty.setPlaying(play = false)
                else devices.routeGroupCommand(viewModel.uiState.value.sessionId, "pause") ?: run {
                    viewModel.setPausedByViewer(true)
                    latestSiloCastMediaController?.pause()
                    true
                }
            },
            playPause = { viewModel.togglePlayback(devices, watchParty) },
            seek = { seconds ->
                if (watchParty != null) watchParty.seek(seconds)
                else devices.routeGroupCommand(viewModel.uiState.value.sessionId, "seek", seconds) ?: run {
                    viewModel.seekImmediate(seconds)
                    true
                }
            },
            stop = {
                watchParty?.leave()
                viewModel.remoteStop()
            },
            selectAudio = { id ->
                castTracks.pickedAudio(viewModel.uiState.value, id)?.let(viewModel::remoteSelectAudio) != null
            },
            selectSubtitle = { id ->
                castTracks.pickedSubtitle(viewModel.uiState.value, id, latestLabelResources)
                    ?.let { viewModel.selectSubtitleOption(it) } != null
            },
            setPlaybackSpeed = { speed ->
                tvSiloCastPlaybackSpeed(inWatchParty = speedLocked(), requested = speed)?.let { applied ->
                    viewModel.onSetPlaybackSpeed(applied)
                    latestSiloCastMediaController?.playbackParameters = PlaybackParameters(applied.toFloat())
                }
            },
            // The phone offers the same server quality ladder as the HUD, so its pick
            // is applied the same way: the server re-plans the stream at that rung.
            setQuality = { qualityId ->
                switchTvPlaybackQuality(
                    viewModel,
                    watchParty,
                    qualityId.takeUnless { it == VIDEO_QUALITY_AUTO_ID } ?: PlaybackQuality.Auto.wireValue,
                )
            },
            setVideoGravity = { value ->
                viewModel.onVideoFillModeChanged(value.toSiloCastVideoFillMode())
            },
            setSubtitleSyncMs = viewModel::onSubtitleDelayChanged,
            setSubtitlePosition = { value ->
                // Remotes from before free positions send a preset, which replaces one.
                val placement = SubtitlePlacement.ofPreset(value.toSiloCastSubtitlePosition())
                viewModel.onEditSubtitleAppearance { it.withPlacement(placement) }
            },
            setVolume = { volume ->
                latestSiloCastMediaController?.let { controller ->
                    val next = volume.toFloat().coerceIn(0f, 1f)
                    siloCastReceiver.recordPlayerVolume(next.toDouble())
                    controller.volume = next
                }
            },
            setMuted = { muted ->
                latestSiloCastMediaController?.let { controller ->
                    siloCastReceiver.recordPlayerMuted(muted, controller.volume.toDouble())
                    controller.volume = if (muted) 0f else siloCastReceiver.retainedPlayerVolume().toFloat()
                }
            },
            playNext = viewModel::playNextEpisodeNow,
            invokeAction = { id ->
                val current = viewModel.uiState.value
                actions.consume(id, current.contentId, current.sessionId)
            },
            allowed = { name ->
                when (name) {
                    SiloCastControlCommand.Play, SiloCastControlCommand.Pause, SiloCastControlCommand.PlayPause ->
                        watchParty?.canPlayPause() != false
                    SiloCastControlCommand.Seek -> watchParty?.canSeek() != false
                    SiloCastControlCommand.SetPlaybackSpeed -> !speedLocked()
                    SiloCastControlCommand.PlayNext -> viewModel.uiState.value.let {
                        watchParty == null && it.nextEpisode != null && it.shuffle == null && !it.isLoading &&
                            !it.awaitingFirstFrame && it.error == null
                    }
                    SiloCastControlCommand.SetVolume, SiloCastControlCommand.SetMuted ->
                        latestSiloCastMediaController != null
                    else -> true
                }
            },
            // A phone's launch never silently replaces the party player.
            launchRefusal = { watchParty?.refuseLaunch() },
        )
        val registration = siloCastReceiver.registerPlayer(
            adapter = adapter,
            launchId = castLaunchId,
            onStaleLaunch = onStaleCastLaunch,
        ) {
            val volumeState = siloCastReceiver.resolvePlayerVolume(
                currentVolume = latestSiloCastMediaController?.volume?.toDouble(),
            )
            val current = viewModel.uiState.value
            current.toSiloCastPlaybackState(
                // Keep the reported speed aligned with the active session.
                playbackSpeed = if (speedLocked()) 1.0 else latestSiloCastPlaybackSpeed,
                hdrEnabled = latestSiloCastHdrEnabled,
                subtitleDelayMs = latestSiloCastSubtitleDelayMs,
                subtitleAppearance = latestSiloCastSubtitleAppearance,
                volumeState = volumeState,
                tracks = castTracks,
                labelResources = latestLabelResources,
            ).copy(contextActions = actions.visible(current.contentId, current.sessionId))
        }
        onDispose { registration.close() }
    }
}

/**
 * Idle controls overlay — bottom-anchored gradient scrim with title + time +
 * progress bar above the transport cluster. Mirrors the tvOS idle overlay
 * pattern (spec §4.1) without yet wiring the full interactive scrubber, which
 * needs an ExoPlayer-backed scrub state machine that's a separate concern.
 */
@Composable
private fun TvPlayerIdleOverlay(
    title: String,
    // "MOVIE · 2026" or "SEVERANCE · S2:E4" above the title.
    eyebrow: String?,
    menus: List<TvPlayerMenu>,
    /** The menu open over the controls, or null. While set, the controls are out of focus. */
    openMenu: TvPlayerMenu?,
    playbackDetail: TvPlaybackDetail?,
    onOpenMenu: (TvPlayerMenu) -> Unit,
    onTransportFocusChanged: (Boolean) -> Unit,
    positionSec: Double,
    durationSec: Double,
    isPaused: Boolean,
    isScrubbing: Boolean,
    scrubPreviewSec: Double,
    scrubThumbnail: androidx.compose.ui.graphics.ImageBitmap?,
    bufferedAheadSec: Double,
    chapters: List<org.siloserver.silo.model.catalog.VersionChapter>,
    markers: org.siloserver.silo.domain.player.MarkerTimeline,
    onPlayPause: () -> Unit,
    onSkipBack: () -> Unit,
    onSkipForward: () -> Unit,
    onBeginScrub: () -> Unit,
    onUpdateScrub: (Double) -> Unit,
    onCommitScrub: () -> Unit,
    onCancelScrub: () -> Unit,
    focusRequest: TvIdleOverlayFocusRequest,
    /** Non-null only while a next episode is resolved and not already shown. */
    onUpNext: (() -> Unit)? = null,
    onClose: () -> Unit,
    // Watch Together transport authority. Solo playback leaves both true.
    // A guest who can't seek gets a no-op scrubber/skip; a guest who can't
    // play/pause (host_only policy) gets a no-op play/pause.
    transportEnabled: Boolean = true,
    playPauseEnabled: Boolean = true,
    /** Resolved video intervals behind [onSkipBack]/[onSkipForward]. */
    skipBackSeconds: Int = LEGACY_TV_VIDEO_SEEK_INTERVALS.backSeconds,
    skipForwardSeconds: Int = LEGACY_TV_VIDEO_SEEK_INTERVALS.forwardSeconds,
    /**
     * Whether Center may toggle playback after committing a scrub.
     *
     * False in a Watch Together room. There, the commit and the play/pause are
     * two independently launched room requests, and the play/pause carries the
     * live position rather than the committed one — so it can land after the
     * seek and pull every participant back to where the scrub started. Solo
     * playback applies both locally and in order, so it keeps the behaviour.
     */
    canToggleAfterCommit: Boolean = true,
    playbackSpeed: Double = 1.0,
) {
    val scrubberFocus = remember { FocusRequester() }
    val transportFocus = remember { TvTransportFocus() }
    val playPauseFocus = transportFocus.requester(TvTransportTarget.PlayPause)
    var idleOverlayHasFocus by remember { mutableStateOf(false) }
    val menuOpen = openMenu != null
    val latestMenuOpen by rememberUpdatedState(menuOpen)
    // Observed per ROW, not for the overlay as a whole. `idleOverlayHasFocus` is
    // hasFocus on the overlay's root, so it is already true whenever ANY control
    // holds focus — including the scrubber. Using it as the arrival test made
    // every request from inside the overlay a no-op: D-pad Down on the scrub bar
    // asks for the transport, the retry loop sees "already focused" and never
    // requests, and focus stays on the bar. That is why reaching the controls
    // needed a Back (which hides the overlay, clearing the flag) before Down.
    var scrubberHasFocus by remember { mutableStateOf(false) }
    var transportHasFocus by remember { mutableStateOf(false) }
    var focusedTarget by remember { mutableStateOf<TvTransportTarget?>(null) }
    // The row leaves with the overlay; its focus must not outlive it.
    val latestOnTransportFocusChanged by rememberUpdatedState(onTransportFocusChanged)
    DisposableEffect(Unit) {
        onDispose { latestOnTransportFocusChanged(false) }
    }
    LaunchedEffect(focusRequest.nonce) {
        // A menu owns focus while it is open; the request that comes with its
        // closing names where focus goes next.
        if (latestMenuOpen) return@LaunchedEffect
        val target = focusRequest.target
        val overlayTarget = when (target) {
            TvIdleOverlayFocusTarget.Scrubber -> scrubberFocus
            TvIdleOverlayFocusTarget.Transport -> playPauseFocus
            is TvIdleOverlayFocusTarget.Button -> transportFocus.requester(target.target)
        }
        requestFocusUntilObserved(
            maxAttempts = TvContentInitialFocusMaxAttempts,
            awaitAttempt = { withFrameNanos { } },
            requestFocus = overlayTarget::requestFocus,
            isFocused = {
                when (target) {
                    TvIdleOverlayFocusTarget.Scrubber -> scrubberHasFocus
                    TvIdleOverlayFocusTarget.Transport -> focusedTarget == TvTransportTarget.PlayPause
                    is TvIdleOverlayFocusTarget.Button -> focusedTarget == target.target
                }
            },
        )
    }
    // Info covers the top of the screen and stands in for the controls; the
    // other menus leave them in view under the menu. Chapters takes the
    // title's place; the other menus keep the title clear of their panel.
    val showsInfo = openMenu != null && tvPlayerMenuShowsInfo(openMenu, playbackDetail)
    val overlayAlpha by animateFloatAsState(if (showsInfo) 0f else 1f, animationSpec = tween(160), label = "idleOverlayAlpha")
    val hidesTitle = openMenu == TvPlayerMenu.Playback && playbackDetail == TvPlaybackDetail.Chapters
    val titleMenuClearance = openMenu?.let { tvPlayerMenuTitleClearance(it, playbackDetail) } ?: 0.dp

    Box(
        modifier = Modifier
            .onFocusChanged { idleOverlayHasFocus = it.hasFocus }
            .fillMaxSize()
            .graphicsLayer { alpha = overlayAlpha }
            .onPreviewKeyEvent { event ->
                when (
                    tvPlayerIdleOverlayRemoteKeyAction(
                        keyCode = event.nativeKeyEvent.keyCode,
                        action = event.nativeKeyEvent.action,
                        repeatCount = event.nativeKeyEvent.repeatCount,
                        metaState = event.nativeKeyEvent.metaState,
                    )
                ) {
                    TvPlayerRemoteKeyAction.PlayPause -> {
                        onPlayPause()
                        true
                    }
                    TvPlayerRemoteKeyAction.FocusTransport -> {
                        // Normally the activity's key bridge takes Down first;
                        // this is the same rule for a press that reaches here.
                        if (!transportHasFocus) {
                            playPauseFocus.claimFocusOrReport(
                                target = "player_transport",
                                action = "remote_focus_transport",
                            )
                        }
                        true
                    }
                    TvPlayerRemoteKeyAction.SkipBack -> {
                        onSkipBack()
                        true
                    }
                    TvPlayerRemoteKeyAction.SkipForward -> {
                        onSkipForward()
                        true
                    }
                    TvPlayerRemoteKeyAction.OpenPlaybackMenu -> {
                        onOpenMenu(TvPlayerMenu.Playback)
                        true
                    }
                    // OpenInfo can't originate here — this surface leaves
                    // dpadDownOpensInfo off, because with the overlay up Down is
                    // how focus reaches the transport row. Handled so the branch
                    // stays exhaustive if that ever changes.
                    TvPlayerRemoteKeyAction.OpenInfo -> {
                        onOpenMenu(TvPlayerMenu.Info)
                        true
                    }
                    // The activity-level remote key bridge acts on Stop before
                    // Compose sees it; consume any copy that gets here.
                    TvPlayerRemoteKeyAction.Stop,
                    TvPlayerRemoteKeyAction.ConsumeOnly,
                    -> true
                    null -> false
                }
            },
    ) {
        // A light shade behind the controls, so a paused picture stays visible.
        // Taller than tvOS's: the text here is larger and reaches higher.
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(240.dp)
                .align(Alignment.BottomCenter)
                .background(
                    Brush.verticalGradient(
                        0.00f to Color.Transparent,
                        0.45f to Color.Black.copy(alpha = 0.42f),
                        1.00f to Color.Black.copy(alpha = 0.66f),
                    ),
                ),
        )

        // Bottom-up: 26dp inset, 44dp transport, 16dp, scrubber (28dp bar
        // + 8dp + clock row), 16dp, then the eyebrow and title. The skip
        // indicator and the subtitle lift below are placed from these numbers.
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.BottomCenter)
                .padding(
                    start = TvPlayerChrome.SideInset,
                    end = TvPlayerChrome.SideInset,
                    bottom = TvPlayerChrome.BottomInset,
                ),
        ) {
            if (title.isNotBlank()) {
                // Laid out even when hidden, so the timeline does not move.
                Column(
                    modifier = Modifier
                        .absolutePadding(right = titleMenuClearance)
                        .graphicsLayer { alpha = if (hidesTitle) 0f else 1f },
                ) {
                    if (!eyebrow.isNullOrBlank()) {
                        androidx.tv.material3.Text(
                            text = eyebrow.uppercase(),
                            style = TvPlayerType.Eyebrow.copy(shadow = TvPlayerChrome.TextShadow),
                            maxLines = 1,
                        )
                    }
                    androidx.tv.material3.Text(
                        text = title,
                        style = TvPlayerType.Title.copy(shadow = TvPlayerChrome.TextShadow),
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 4.dp, bottom = 16.dp),
                    )
                }
            }

            // Interactive scrubber — capsule track with chapter ticks, interval
            // skip, hold-to-auto-seek, and Select to commit. tvOS spec §4.1.
            LeftToRight {
                TvPlayerScrubber(
                    modifier = Modifier.onFocusChanged { scrubberHasFocus = it.hasFocus },
                    focusEnabled = !menuOpen,
                    positionSec = positionSec,
                    durationSec = durationSec,
                    bufferedAheadSec = bufferedAheadSec,
                    isScrubbing = isScrubbing,
                    scrubPreviewSec = scrubPreviewSec,
                    previewThumbnail = scrubThumbnail,
                    chapters = chapters.map {
                        ChapterInfo(
                            timeSec = it.startSeconds,
                            title = it.title.ifBlank { null },
                        )
                    },
                    markers = markers,
                    cancelOnBlur = false,
                    skipBackSeconds = skipBackSeconds,
                    skipForwardSeconds = skipForwardSeconds,
                    onSkipBack = onSkipBack,
                    onSkipForward = onSkipForward,
                    onBeginScrub = onBeginScrub,
                    onUpdateScrub = onUpdateScrub,
                    onCommitScrub = onCommitScrub,
                    onCancelScrub = onCancelScrub,
                    onRequestFocus = scrubberFocus,
                    onPlayPause = onPlayPause,
                    canToggleAfterCommit = canToggleAfterCommit,
                    playbackSpeed = playbackSpeed,
                    onMoveDownToTransport = {
                        playPauseFocus.claimFocusOrReport(
                            target = "player_transport",
                            action = "scrubber_move_down",
                        )
                    },
                    onExitWhenIdle = onClose,
                )

                Spacer(modifier = Modifier.height(16.dp))

                TvPlayerTransportCluster(
                    modifier = Modifier.onFocusChanged { state ->
                        transportHasFocus = state.hasFocus
                        onTransportFocusChanged(state.hasFocus)
                        if (!state.hasFocus) focusedTarget = null
                    },
                    isPlaying = !isPaused,
                    skipBackSeconds = skipBackSeconds,
                    skipForwardSeconds = skipForwardSeconds,
                    onSkipBack = onSkipBack,
                    onPlayPause = onPlayPause,
                    onSkipForward = onSkipForward,
                    menus = menus,
                    openMenu = openMenu,
                    onOpenMenu = onOpenMenu,
                    onUpNext = onUpNext,
                    onClose = onClose,
                    focus = transportFocus,
                    onFocusedTarget = { target -> focusedTarget = target },
                    onMoveUpToScrubber = {
                        scrubberFocus.claimFocusOrReport(
                            target = "player_scrubber",
                            action = "transport_move_up",
                        )
                    },
                )
            }
        }

    }
}

/**
 * The small line above the player title: "SEVERANCE · S2:E4" for an episode
 * (whose title is the episode's own), "MOVIE · 2026" for a film.
 */
@Composable
internal fun tvPlayerEyebrow(state: TvPlayerViewModel.UiState): String? {
    val series = state.seriesTitle?.takeIf { it.isNotBlank() }
    if (series != null) {
        val code = state.seasonNumber?.let { season ->
            state.episodeNumber?.let {
                EpisodeLabel.text(season, it, state.episodeLabels, state.episodeAirDate, EpisodeCodeStyle.Colon).text()
            }
        }
        return listOfNotNull(series, code).joinToString(" · ")
    }
    val kind = stringResource(CommonR.string.player_eyebrow_movie).takeIf { state.contentType == "movie" }
    return listOfNotNull(kind, state.year?.let { LocaleFormat.integer(it, currentNumberLocale()) }).joinToString(" · ").ifBlank { null }
}

@Composable
private fun formatSleepCountdown(seconds: Int): String {
    val s = seconds.coerceAtLeast(0)
    val m = s / 60
    val sec = LocaleFormat.integer(s % 60)
    return if (m > 0) {
        stringResource(CommonR.string.catalog_runtimeMinutesSeconds, LocaleFormat.integer(m), sec)
    } else {
        stringResource(CommonR.string.catalog_runtimeSeconds, sec)
    }
}

/**
 * Top-end Watch Party pill: the live member count, and the party code for a
 * member who can manage the room (host).
 */
@Composable
private fun TvRoomIndicator(
    memberCount: Int,
    joinCode: String?,
) {
    Column(
        modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .background(Color.Black.copy(alpha = 0.55f))
            .padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalAlignment = Alignment.End,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        androidx.tv.material3.Text(
            text = pluralStringResource(CommonR.plurals.player_watchParty_watching, memberCount, memberCount),
            color = Color.White,
            style = androidx.tv.material3.MaterialTheme.typography.labelLarge,
        )
        if (joinCode != null) {
            androidx.tv.material3.Text(
                text = stringResource(CommonR.string.player_watchParty_partyCode, joinCode),
                color = Color.White.copy(alpha = 0.80f),
                style = androidx.tv.material3.MaterialTheme.typography.labelMedium,
            )
        }
    }
}

/**
 * End-of-playback Up-Next overlay (mirrors tvOS `PlayerNextUpScreen`). A 16:9
 * mini-player pane on the left containing the mounted player, beside a
 * next-episode panel on the right: an "Up Next" / "Playing Next" eyebrow,
 * series and episode metadata, a Play Now
 * primary button, a Keep Watching dismiss button, a Back button, an auto-play
 * countdown ring (a card raised at the end counts a wall clock to zero and then
 * plays the next episode; one raised at the credits marker mirrors the
 * remaining playback time and waits for the stream to actually end), and
 * finished / loading states when no next episode is available.
 *
 * Replaces the old "Still watching?" dialog as the sole end-of-playback
 * surface; the pass-out gate now manifests as the overlay appearing WITHOUT a
 * countdown ring (the user must explicitly choose).
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
private fun TvPlayerNextUpOverlay(
    nextEpisode: NextEpisodeState?,
    /** What [nextEpisode]'s absence means. */
    lookup: TvNextUpLookup,
    /** The series or movie the viewer finished; null when that isn't certain. */
    finishedTitle: String?,
    finishedIsEpisode: Boolean,
    videoEnded: Boolean,
    /** Why [nextEpisode] did not start when playback moved on to it. */
    startFailure: TvNextUpStartFailure?,
    /** Why this item stopped before its end. */
    earlyEnd: EarlyEndReason?,
    countdownSeconds: Int?,
    countdownTotalSeconds: Int,
    autoPlayEnabled: Boolean,
    onPlayNow: () -> Unit,
    onKeepWatching: () -> Unit,
    onToggleAutoPlay: () -> Unit,
    onBack: () -> Unit,
    onVideoBoundsChanged: (Rect) -> Unit,
    // The video playing in the frame is loading; the spinner sits on it.
    spinnerVisible: Boolean = false,
    // Set while a shuffle plays: the next item is a random pick, and the
    // viewer can pick another or stop shuffling.
    shuffle: TvShuffleUiState? = null,
    onPickAnother: () -> Unit = {},
    onStopShuffling: () -> Unit = {},
    // Other items in progress, shown under the panel (tvOS On Deck parity).
    onDeckItems: List<TvOnDeckItem> = emptyList(),
    onPlayOnDeckItem: (TvOnDeckItem) -> Unit = {},
) {
    // Nothing starts by itself then, so the room goes to the message and the
    // buttons: the panel must show them without scrolling.
    val hasMessage = startFailure != null || earlyEnd != null
    val primaryFocus = remember { FocusRequester() }
    var upNextHasFocus by remember { mutableStateOf(false) }
    LaunchedEffect(nextEpisode?.contentId, videoEnded) {
        requestFocusUntilObserved(
            maxAttempts = TvContentInitialFocusMaxAttempts,
            awaitAttempt = { withFrameNanos { } },
            requestFocus = primaryFocus::requestFocus,
            isFocused = { upNextHasFocus },
        )
    }

    var overlayCoordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    var paneCoordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    // onGloballyPositioned hands back the same coordinates object on every
    // layout, so its state never changes; these bounds do, and reading them
    // in the hole redraws the cut-out whenever the pane moves.
    var paneBoundsInRoot by remember { mutableStateOf(androidx.compose.ui.geometry.Rect.Zero) }
    BoxWithConstraints(
        modifier = Modifier
            .onFocusChanged { upNextHasFocus = it.hasFocus }
            .onGloballyPositioned { overlayCoordinates = it }
            .fillMaxSize(),
    ) {
        // tvOS grid, five cards wide so everything fits one screen: On Deck
        // cards span the content column, the preview covers the first two.
        val cardSpacing = 20.dp
        val onDeckCardWidth = (maxWidth - 160.dp - cardSpacing * 4) / 5
        // tvOS backgroundArtwork: the next episode's still, else the first
        // On Deck item's art (an episode's series backdrop when its card
        // carries one). Art spoiler protection hides is skipped.
        val spoilers = org.siloserver.silo.common.cards.LocalEpisodeSpoilerPrefs.current
        val backdrop = nextEpisode
            ?.takeUnless { it.isEpisode && spoilers.hidesImage(it.isUnwatched, it.stillIsEpisodeStill) }
            ?.stillUrl?.takeIf { it.isNotBlank() }?.let { it to null }
            ?: onDeckItems.firstNotNullOfOrNull { item ->
                when {
                    item.seriesBackdropUrl != null -> item.seriesBackdropUrl to item.seriesBackdropThumbhash
                    spoilers.hidesImage(item.unwatchedEpisode, item.artIsEpisodeStill) -> null
                    else -> item.artUrl to item.artThumbhash
                }
            }
        TvNextUpBackdrop(
            url = backdrop?.first,
            thumbhash = backdrop?.second,
            hole = {
                paneBoundsInRoot
                val overlay = overlayCoordinates
                val pane = paneCoordinates
                if (overlay != null && pane != null && overlay.isAttached && pane.isAttached) {
                    overlay.localBoundingBoxOf(pane)
                } else {
                    null
                }
            },
        )
        // One fixed screen, never scrolled: the video is a separate surface
        // placed at the pane's bounds, and it cannot follow a scroll. Only the
        // panel may scroll, and only when a focused control is off screen (TV's
        // default focus pivot would scroll it on every move).
        CompositionLocalProvider(LocalBringIntoViewSpec provides TvSmoothBringIntoViewSpec) {
        Column(modifier = Modifier.fillMaxSize()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentAlignment = Alignment.Center,
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 80.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(cardSpacing),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // The existing PlayerView is measured and placed into this pane.
                    // It stays mounted while the successor prepares.
                    Box(
                        modifier = Modifier
                            .width(onDeckCardWidth * 2 + cardSpacing)
                            .aspectRatio(16f / 9f)
                            .onGloballyPositioned {
                                paneCoordinates = it
                                paneBoundsInRoot = it.boundsInRoot()
                                onVideoBoundsChanged(it.videoViewportBounds())
                            }
                            .clip(RoundedCornerShape(8.dp))
                            .border(
                                width = 1.dp,
                                color = Color.White.copy(alpha = 0.16f),
                                shape = RoundedCornerShape(8.dp),
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (spinnerVisible) TvPlayerLoadingSpinner()
                    }

                    // Next-episode panel. It scrolls on its own when its content
                    // outgrows the space above On Deck (large font sizes, a
                    // shuffle's extra rows); the video pane beside it stays put.
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(if (hasMessage) 8.dp else 12.dp),
                    ) {
                        shuffle?.scopeLabel?.let { scope ->
                            Row(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(percent = 50))
                                    .background(Color.White.copy(alpha = 0.10f))
                                    .padding(horizontal = 14.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                androidx.tv.material3.Icon(
                                    imageVector = Icons.Filled.Shuffle,
                                    contentDescription = null,
                                    tint = Color.White.copy(alpha = 0.75f),
                                    modifier = Modifier.size(16.dp),
                                )
                                androidx.tv.material3.Text(
                                    text = stringResourceWithNames(CommonR.string.upNext_shuffling, scope.text(localizedResources()::seasonLabel)),
                                    color = Color.White.copy(alpha = 0.75f),
                                    style = androidx.tv.material3.MaterialTheme.typography.labelLarge,
                                    maxLines = 1,
                                )
                            }
                        }
                        val lookingUp = nextEpisode == null && lookup == TvNextUpLookup.Loading
                        val eyebrow = stringResource(
                            when {
                                nextEpisode == null && !lookingUp -> if (videoEnded) {
                                    CommonR.string.upNext_headingFinished
                                } else {
                                    CommonR.string.upNext_headingNothing
                                }
                                shuffle != null -> CommonR.string.upNext_headingShuffle
                                videoEnded && startFailure == null -> CommonR.string.upNext_headingEnded
                                else -> CommonR.string.upNext_heading
                            },
                        )
                        androidx.tv.material3.Text(
                            text = eyebrow.displayUppercase(),
                            color = Color.White.copy(alpha = 0.52f),
                            style = androidx.tv.material3.MaterialTheme.typography.labelLarge,
                        )

                        // A failed start is the newer news, and only one message fits.
                        earlyEnd?.takeIf { startFailure == null }?.let { reason ->
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                androidx.tv.material3.Text(
                                    text = stringResource(reason.titleRes),
                                    color = Color(0xFFFFB4AB),
                                    style = androidx.tv.material3.MaterialTheme.typography.titleMedium,
                                )
                                androidx.tv.material3.Text(
                                    text = stringResource(reason.textRes),
                                    color = Color(0xFFFFB4AB),
                                    style = androidx.tv.material3.MaterialTheme.typography.bodyMedium,
                                )
                            }
                        }
                        if (nextEpisode != null) {
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                // A shuffled movie has no series line; its own title heads the panel.
                                val heading = nextEpisode.seriesTitle?.takeIf { it.isNotBlank() }
                                    ?: nextEpisode.title.takeUnless { nextEpisode.isEpisode }
                                // Why an episode didn't start can take four lines in large text. It is
                                // from the series on screen, so its own line names it; a shuffle's may not be.
                                val showsHeading = startFailure == null || shuffle != null || !nextEpisode.isEpisode
                                heading?.takeIf { showsHeading }?.let { title ->
                                    androidx.tv.material3.Text(
                                        text = title,
                                        color = Color.White,
                                        style = androidx.tv.material3.MaterialTheme.typography.headlineSmall,
                                        maxLines = 1,
                                    )
                                }
                                if (nextEpisode.isEpisode) Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    androidx.tv.material3.Text(
                                        text = EpisodeLabel.text(
                                            nextEpisode.seasonNumber,
                                            nextEpisode.episodeNumber,
                                            nextEpisode.episodeLabels,
                                            nextEpisode.airDate,
                                            EpisodeCodeStyle.Dotted,
                                        ).text(),
                                        color = Color.White.copy(alpha = 0.62f),
                                        style = androidx.tv.material3.MaterialTheme.typography.titleMedium,
                                    )
                                    androidx.tv.material3.Text(
                                        text = nextEpisode.title ?: stringResource(CommonR.string.upNext_nextEpisode),
                                        color = Color.White,
                                        style = androidx.tv.material3.MaterialTheme.typography.titleMedium,
                                        maxLines = 1,
                                        modifier = Modifier.weight(1f, fill = false),
                                    )
                                    // Runtime shares the episode line to keep the panel short.
                                    if (nextEpisode.runtimeMinutes > 0) {
                                        androidx.tv.material3.Text(
                                            text = "· ${
                                                pluralStringResource(
                                                    CommonR.plurals.upNext_runtime,
                                                    nextEpisode.runtimeMinutes,
                                                    nextEpisode.runtimeMinutes,
                                                )
                                            }",
                                            color = Color.White.copy(alpha = 0.46f),
                                            style = androidx.tv.material3.MaterialTheme.typography.titleMedium,
                                        )
                                    }
                                }
                                if (!nextEpisode.isEpisode && nextEpisode.runtimeMinutes > 0) {
                                    androidx.tv.material3.Text(
                                        text = pluralStringResource(
                                            CommonR.plurals.upNext_runtime,
                                            nextEpisode.runtimeMinutes,
                                            nextEpisode.runtimeMinutes,
                                        ),
                                        color = Color.White.copy(alpha = 0.46f),
                                        style = androidx.tv.material3.MaterialTheme.typography.labelMedium,
                                    )
                                }
                                val hidesOverview = org.siloserver.silo.common.cards.LocalEpisodeSpoilerPrefs.current
                                    .hidesOverview(nextEpisode.isUnwatched)
                                nextEpisode.overview?.takeIf { it.isNotBlank() && !hidesOverview && !hasMessage }?.let { overview ->
                                    androidx.tv.material3.Text(
                                        text = overview,
                                        color = Color.White.copy(alpha = 0.58f),
                                        style = androidx.tv.material3.MaterialTheme.typography.bodyMedium,
                                        maxLines = 2,
                                    )
                                }
                            }

                            Row(
                                horizontalArrangement = Arrangement.spacedBy(20.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                TvDialogActionRow(
                                    title = stringResource(CommonR.string.upNext_playNow),
                                    onClick = onPlayNow,
                                    modifier = Modifier
                                        .tvNextUpPillWidth(min = 220.dp)
                                        .focusRequester(primaryFocus),
                                )
                                if (countdownSeconds != null) {
                                    TvCountdownRing(
                                        seconds = countdownSeconds,
                                        totalSeconds = countdownTotalSeconds,
                                    )
                                }
                            }

                            // A pick that failed is the shuffle's current one already: Play tries it again.
                            if (shuffle != null && startFailure == null) {
                                TvDialogActionRow(
                                    title = stringResource(CommonR.string.upNext_pickAnother),
                                    onClick = onPickAnother,
                                    enabled = !shuffle.pickingAnother,
                                    modifier = Modifier.tvNextUpPillWidth(min = 260.dp),
                                )
                            }
                            // Keep Watching and Exit Playback share a row when both
                            // fit the panel; longer translations stack them, as on
                            // Apple TV.
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(16.dp),
                                verticalArrangement = Arrangement.spacedBy(16.dp),
                            ) {
                                // Moving on ended the stream behind this card; only an early end leaves more to watch.
                                if (!videoEnded && (startFailure == null || earlyEnd != null)) {
                                    TvDialogActionRow(
                                        title = stringResource(CommonR.string.upNext_keepWatching),
                                        onClick = onKeepWatching,
                                        modifier = Modifier.tvNextUpPillWidth(min = 220.dp),
                                    )
                                }
                                TvDialogActionRow(
                                    title = stringResource(CommonR.string.upNext_close),
                                    onClick = onBack,
                                    modifier = Modifier.tvNextUpPillWidth(min = 140.dp),
                                )
                            }
                            shuffle?.message?.let { message ->
                                androidx.tv.material3.Text(
                                    text = tvPlayerMessageText(message),
                                    color = Color(0xFFFFB4AB),
                                    style = androidx.tv.material3.MaterialTheme.typography.bodyMedium,
                                )
                            }
                            startFailure?.let { failure ->
                                androidx.tv.material3.Text(
                                    text = tvStartFailureText(failure, shuffling = shuffle != null, hasOnDeck = onDeckItems.isNotEmpty()),
                                    color = Color(0xFFFFB4AB),
                                    style = androidx.tv.material3.MaterialTheme.typography.bodyMedium,
                                )
                            }
                            // Interactive toggle (was a dead focusable): OK flips
                            // auto-play; focus inverts the pill so the D-pad stop is
                            // visible.
                            var autoPlayToggleFocused by remember { mutableStateOf(false) }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                if (!hasMessage) androidx.tv.material3.Text(
                                    text = stringResource(
                                        if (autoPlayEnabled) CommonR.string.upNext_autoPlayOn else CommonR.string.upNext_autoPlayOff,
                                    ),
                                    color = if (autoPlayToggleFocused) Color.Black else Color.White.copy(alpha = 0.54f),
                                    style = androidx.tv.material3.MaterialTheme.typography.labelMedium,
                                    modifier = Modifier
                                        .onFocusChanged { autoPlayToggleFocused = it.isFocused }
                                        .clip(RoundedCornerShape(percent = 50))
                                        .background(if (autoPlayToggleFocused) Color.White else Color.Transparent)
                                        .clickable { onToggleAutoPlay() }
                                        .padding(horizontal = 12.dp, vertical = 4.dp),
                                )
                                if (shuffle != null) {
                                    var stopFocused by remember { mutableStateOf(false) }
                                    if (!hasMessage) androidx.tv.material3.Text(
                                        text = "·",
                                        color = Color.White.copy(alpha = 0.54f),
                                        style = androidx.tv.material3.MaterialTheme.typography.labelMedium,
                                    )
                                    androidx.tv.material3.Text(
                                        text = stringResource(CommonR.string.upNext_stopShuffling),
                                        color = if (stopFocused) Color.Black else Color.White.copy(alpha = 0.54f),
                                        style = androidx.tv.material3.MaterialTheme.typography.labelMedium,
                                        modifier = Modifier
                                            .onFocusChanged { stopFocused = it.isFocused }
                                            .clip(RoundedCornerShape(percent = 50))
                                            .background(if (stopFocused) Color.White else Color.Transparent)
                                            .clickable { onStopShuffling() }
                                            .padding(horizontal = 12.dp, vertical = 4.dp),
                                    )
                                }
                            }
                        } else {
                            if (lookingUp) {
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    CircularProgressIndicator(
                                        color = TvPlayerChrome.Paper,
                                        strokeWidth = 2.dp,
                                        modifier = Modifier.size(22.dp),
                                    )
                                    androidx.tv.material3.Text(
                                        text = stringResource(
                                            if (shuffle != null) CommonR.string.upNext_picking else CommonR.string.upNext_finding,
                                        ),
                                        color = Color.White,
                                        style = androidx.tv.material3.MaterialTheme.typography.headlineSmall,
                                    )
                                }
                            } else {
                                TvNextUpFinishedText(
                                    lookup = lookup,
                                    finishedTitle = finishedTitle,
                                    finishedIsEpisode = finishedIsEpisode,
                                    videoEnded = videoEnded,
                                    stoppedEarly = earlyEnd != null,
                                    shuffling = shuffle != null,
                                    hasOnDeck = onDeckItems.isNotEmpty(),
                                )
                            }
                            if (!videoEnded) {
                                TvDialogActionRow(
                                    title = stringResource(CommonR.string.upNext_keepWatching),
                                    onClick = onKeepWatching,
                                    modifier = Modifier
                                        .tvNextUpPillWidth(min = 260.dp)
                                        .focusRequester(primaryFocus),
                                )
                                TvDialogActionRow(
                                    title = stringResource(CommonR.string.upNext_close),
                                    onClick = onBack,
                                    modifier = Modifier.tvNextUpPillWidth(min = 160.dp),
                                )
                            } else {
                                TvDialogActionRow(
                                    title = stringResource(CommonR.string.upNext_close),
                                    onClick = onBack,
                                    modifier = Modifier
                                        .tvNextUpPillWidth(min = 160.dp)
                                        .focusRequester(primaryFocus),
                                )
                            }
                        }
                    }
                }
            }
            if (onDeckItems.isNotEmpty()) {
                TvNextUpOnDeckRow(
                    items = onDeckItems,
                    cardWidth = onDeckCardWidth,
                    cardSpacing = cardSpacing,
                    onPlay = onPlayOnDeckItem,
                )
            }
        }
        }
    }
}

/** Up Next's heading and message with nothing to play, worded as on Apple TV. */
@Composable
private fun TvNextUpFinishedText(
    lookup: TvNextUpLookup,
    finishedTitle: String?,
    finishedIsEpisode: Boolean,
    videoEnded: Boolean,
    /** Why it stopped is the heading already. */
    stoppedEarly: Boolean,
    shuffling: Boolean,
    hasOnDeck: Boolean,
) {
    val lookupFailed = lookup == TvNextUpLookup.Failed
    val nothingNext = lookup == TvNextUpLookup.NothingNext
    val title = finishedTitle?.takeIf { it.isNotBlank() && videoEnded && nothingNext && !shuffling }
    if (!stoppedEarly) {
        androidx.tv.material3.Text(
            text = when {
                title != null -> stringResourceWithNames(CommonR.string.upNext_finishedTitle, title)
                videoEnded -> stringResource(CommonR.string.upNext_endOfPlayback)
                else -> stringResource(CommonR.string.upNext_almostFinished)
            },
            color = Color.White,
            style = androidx.tv.material3.MaterialTheme.typography.headlineSmall,
            maxLines = 2,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
        )
    }
    val message = when {
        shuffling -> if (lookupFailed) CommonR.string.upNext_shuffleContinueFailed else CommonR.string.upNext_shuffleDone
        lookupFailed -> if (hasOnDeck) CommonR.string.upNext_lookupFailed else CommonR.string.upNext_lookupFailedAlone
        finishedIsEpisode && nothingNext -> if (hasOnDeck) CommonR.string.upNext_noNextOnDeck else CommonR.string.upNext_noNext
        else -> CommonR.string.upNext_pickFromOnDeck.takeIf { hasOnDeck }
    }
    message?.let {
        androidx.tv.material3.Text(
            text = stringResource(it),
            color = Color.White.copy(alpha = 0.62f),
            style = androidx.tv.material3.MaterialTheme.typography.bodyMedium,
        )
    }
}

/**
 * Width of an Up Next action pill: [min] at least, and wider when a translation
 * needs it, so the label stays on one line (tvOS parity).
 */
private fun Modifier.tvNextUpPillWidth(min: Dp): Modifier =
    widthIn(min = min).width(IntrinsicSize.Max)

/**
 * Full-screen artwork behind the Up Next overlay (tvOS `backgroundArtwork`):
 * dimmed so it tints rather than shows. `Modifier.blur` does nothing before
 * Android 12 (the SHIELD runs 11), so the softness comes from decoding the
 * image tiny and scaling it up. The [hole] — the mini-player pane — is
 * cleared so the video drawn beneath this overlay stays visible.
 */
@Composable
private fun TvNextUpBackdrop(url: String?, thumbhash: String?, hole: () -> androidx.compose.ui.geometry.Rect?) {
    if (url.isNullOrBlank() && thumbhash.isNullOrBlank()) return
    val holeRadius = with(androidx.compose.ui.platform.LocalDensity.current) { 8.dp.toPx() }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .graphicsLayer { compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.Offscreen }
            .drawWithContent {
                drawContent()
                hole()?.let { rect ->
                    drawRoundRect(
                        color = Color.Black,
                        topLeft = rect.topLeft,
                        size = rect.size,
                        cornerRadius = androidx.compose.ui.geometry.CornerRadius(holeRadius),
                        blendMode = androidx.compose.ui.graphics.BlendMode.Clear,
                    )
                }
            },
    ) {
        ThumbhashImage(
            url = url,
            thumbhash = thumbhash,
            contentDescription = null,
            decodeSizePx = 48,
            // Its own cache entry: under the URL alone, a full-size copy
            // cached by another screen comes back sharp instead of tiny.
            cacheKey = url?.let { "next-up-backdrop:$it" },
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    scaleX = 1.12f
                    scaleY = 1.12f
                },
        )
        // tvOS dims to ~4% (0.18 under a 0.78 scrim), which barely reads on a
        // TV in a dim room; keep ~40% and let the scrim carry legibility.
        Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.6f)))
        // Deeper at the bottom so the On Deck row reads over the art.
        Box(
            Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        0.55f to Color.Transparent,
                        1f to Color.Black.copy(alpha = 0.85f),
                    ),
                ),
        )
    }
}

/** The Up Next overlay's On Deck row: other items in progress (tvOS parity). */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun TvNextUpOnDeckRow(
    items: List<TvOnDeckItem>,
    cardWidth: androidx.compose.ui.unit.Dp,
    cardSpacing: androidx.compose.ui.unit.Dp,
    onPlay: (TvOnDeckItem) -> Unit,
) {
    val spoilers = org.siloserver.silo.common.cards.LocalEpisodeSpoilerPrefs.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        androidx.tv.material3.Text(
            text = stringResource(CommonR.string.upNext_onDeck),
            color = Color.White.copy(alpha = 0.86f),
            style = androidx.tv.material3.MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(horizontal = 80.dp),
        )
        // TV's default focus pivot slides the row so the focused card sits a
        // third of the way across, shifting it left as focus arrives from the
        // panel; scroll only when a card nears an edge.
        CompositionLocalProvider(LocalBringIntoViewSpec provides TvSmoothBringIntoViewSpec) {
            androidx.compose.foundation.lazy.LazyRow(
                contentPadding = PaddingValues(horizontal = 80.dp),
                horizontalArrangement = Arrangement.spacedBy(cardSpacing),
            ) {
                items(items.size, key = { items[it].contentId }) { index ->
                    val item = items[index]
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        TvMediaCard(
                            title = item.title,
                            hideArtwork = spoilers.hidesImage(item.unwatchedEpisode, item.artIsEpisodeStill),
                            posterUrl = item.artUrl,
                            posterThumbhash = item.artThumbhash,
                            onClick = { onPlay(item) },
                            progress = item.progressFraction,
                            userState = item.userState,
                            overlay = item.overlay,
                            artworkAspectRatio = 16f / 9f,
                            width = cardWidth,
                        )
                        tvOnDeckSubtitle(item)?.let { subtitle ->
                            androidx.tv.material3.Text(
                                text = subtitle,
                                color = Color.White.copy(alpha = 0.52f),
                                style = androidx.tv.material3.MaterialTheme.typography.labelMedium,
                                maxLines = 1,
                                modifier = Modifier.width(cardWidth),
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Auto-play countdown ring (tvOS CountdownRing). A circular track with a white
 * progress arc draining as the countdown runs, the remaining seconds centered.
 */
@Composable
private fun TvCountdownRing(seconds: Int, totalSeconds: Int) {
    val progress = if (totalSeconds > 0) {
        (seconds.toFloat() / totalSeconds.toFloat()).coerceIn(0f, 1f)
    } else 0f
    Box(
        modifier = Modifier.size(58.dp),
        contentAlignment = Alignment.Center,
    ) {
        androidx.compose.foundation.Canvas(modifier = Modifier.fillMaxSize()) {
            val stroke = androidx.compose.ui.graphics.drawscope.Stroke(
                width = 3.dp.toPx(),
                cap = androidx.compose.ui.graphics.StrokeCap.Round,
            )
            drawCircle(
                color = Color.White.copy(alpha = 0.12f),
                style = stroke,
            )
            drawArc(
                color = Color.White,
                startAngle = -90f,
                sweepAngle = 360f * progress,
                useCenter = false,
                style = stroke,
            )
        }
        androidx.tv.material3.Text(
            text = LocaleFormat.integer(seconds, currentNumberLocale()),
            color = Color.White,
            style = androidx.tv.material3.MaterialTheme.typography.titleMedium,
        )
    }
}

private fun PlayerTrackEntry.toVideoTrackEntry(): VideoPlayerTrackEntry =
    VideoPlayerTrackEntry(
        index = index,
        label = label,
        language = language,
        isSelected = isSelected,
    )

private fun PlaybackExecutionPlan?.validatedPassthroughCodecs(): List<String> {
    val plan = this ?: return emptyList()
    return plan.source.audioCodec
        ?.takeIf { plan.claims.audio.passthrough }
        ?.let { listOf(it) }
        .orEmpty()
}

private const val TAG = "TvPlayerScreen"

/**
 * How long a capability change waits before track-selection presets are
 * re-applied, so an audio sink that is being rebuilt is not asked to reselect
 * mid-rebuild. Long enough to cover a KVM input switch settling; short enough
 * that a genuine capability change (AVR powered on, headphones paired) still
 * takes effect while the viewer is watching.
 */
private const val TrackSelectionSettleMs = 1_500L

/**
 * Flatten an ExoPlayer [Tracks] object into TV-facing entries. Audio/video
 * keep the legacy group-level mapping. Text tracks flatten every format inside
 * each Media3 group because sidecar subtitles can share one group; their
 * `index` is the flat text-track ordinal expected by [SubtitleManager].
 */
internal fun extractTrackEntries(tracks: Tracks, type: Int): List<PlayerTrackEntry> {
    val result = mutableListOf<PlayerTrackEntry>()
    var groupIndex = 0
    var flatTextIndex = 0
    for (group in tracks.groups) {
        if (group.type != type) continue
        val mediaGroup = group.mediaTrackGroup
        if (type == C.TRACK_TYPE_TEXT) {
            for (trackIndex in 0 until group.length) {
                val format = group.getTrackFormat(trackIndex)
                val media3FlatTextIndex = flatTextIndex
                flatTextIndex++
                val label = format.label.orEmpty().ifBlank { format.language?.uppercase() ?: "" }
                val codecOrMime = format.subtitleCodecOrMime()
                val forced = format.selectionFlags and C.SELECTION_FLAG_FORCED != 0
                val hearingImpaired =
                    format.roleFlags and
                        (C.ROLE_FLAG_CAPTION or C.ROLE_FLAG_DESCRIBES_MUSIC_AND_SOUND) != 0 ||
                        subtitleLabelIndicatesHearingImpaired(label)
                result.add(
                    PlayerTrackEntry(
                        index = media3FlatTextIndex,
                        trackId = format.id,
                        label = label,
                        language = format.language,
                        isSelected = group.isTrackSelected(trackIndex),
                        codecOrMime = codecOrMime,
                        isForced = forced,
                        isHearingImpaired = hearingImpaired,
                        displayLabel = formatSubtitleTrackDisplayLabel(
                            rawLabel = label,
                            language = format.language,
                            codecOrMime = codecOrMime,
                            isForced = forced,
                            index = flatTextIndex,
                        ),
                    ),
                )
            }
            continue
        }
        val format = if (mediaGroup.length > 0) mediaGroup.getFormat(0) else null
        val label = format?.label.orEmpty().ifBlank { format?.language?.uppercase() ?: "" }
        val language = format?.language
        val selected = group.isSelected
        result.add(
            PlayerTrackEntry(
                index = groupIndex,
                label = label,
                language = language,
                isSelected = selected,
                codecOrMime = format?.sampleMimeType ?: format?.codecs,
                channelCount = format?.channelCount?.coerceAtLeast(0) ?: 0,
                displayLabel = label,
            ),
        )
        groupIndex++
    }
    return result
}

private fun Format.subtitleCodecOrMime(): String? =
    if (sampleMimeType == "application/x-media3-cues") {
        codecs ?: sampleMimeType
    } else {
        sampleMimeType ?: codecs
    }

/**
 * A row of the HUD Quality picker, built from the plan's quality menu by
 * [authoritativePlaybackQualityOptions]. [id] is the `quality_preference` a
 * pick sends: a server entry's label, or `auto`.
 */
data class VideoQualityOption(
    val id: String,
    val label: String,
    val isSelected: Boolean,
    val resolution: String? = null,
    val bitrateLabel: String? = null,
)

/**
 * Silo Cast's Auto id from before the menu carried its own `auto` row: still
 * accepted from remotes, never reported.
 */
internal const val VIDEO_QUALITY_AUTO_ID = "-1"

/**
 * The quality id Silo Cast reports: the selected row's, or empty when none is.
 * No row is selected when a fixed preference plays something no row names,
 * such as the source unchanged, so the remote must check nothing rather than
 * Auto. The wire field is a non-optional string, hence empty over null.
 */
internal fun siloCastActiveQualityId(videoQualities: List<VideoQualityOption>): String =
    videoQualities.firstOrNull { it.isSelected }?.id.orEmpty()

internal fun resizeModeForVideoFillMode(mode: VideoFillMode): Int = when (mode) {
    VideoFillMode.Fit -> AspectRatioFrameLayout.RESIZE_MODE_FIT
    VideoFillMode.Zoom -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
    VideoFillMode.Stretch -> AspectRatioFrameLayout.RESIZE_MODE_FILL
}

private const val FitSurfaceScale = 1.0f

internal fun applyPlayerViewVideoFillMode(view: PlayerView, mode: VideoFillMode) {
    view.resizeMode = resizeModeForVideoFillMode(mode)
    val surface = view.getVideoSurfaceView()
    surface?.let { videoSurface ->
        fun applyScale() {
            videoSurface.pivotX = videoSurface.width / 2f
            videoSurface.pivotY = videoSurface.height / 2f
            videoSurface.scaleX = FitSurfaceScale
            videoSurface.scaleY = FitSurfaceScale
        }
        applyScale()
        if (videoSurface.width == 0 || videoSurface.height == 0) {
            videoSurface.post { applyScale() }
        }
    }
    Log.i(
        TAG,
        "TV aspect mode=$mode resize=${view.resizeMode} surfaceScale=$FitSurfaceScale " +
            "surface=${surface?.javaClass?.simpleName ?: "none"}",
    )
}

private fun TvPlayerViewModel.UiState.toSiloCastPlaybackState(
    playbackSpeed: Double,
    hdrEnabled: Boolean,
    subtitleDelayMs: Int,
    subtitleAppearance: SubtitleAppearance,
    volumeState: SiloCastVolumeState,
    tracks: TvSiloCastTracks,
    labelResources: Resources,
): SiloCastPlaybackState {
    // tvOS shape: "Series · S1 · E2", so remotes read the same for either TV.
    // A date-labeled series (sports) sends the air date for both numbers.
    val code = if (seasonNumber != null && episodeNumber != null) {
        listOf(EpisodeLabel.englishText(seasonNumber, episodeNumber, episodeLabels, episodeAirDate, EpisodeCodeStyle.Spaced))
    } else {
        listOfNotNull(seasonNumber?.let { "S$it" }, episodeNumber?.let { "E$it" })
    }
    return SiloCastPlaybackState(
        contentId = contentId,
        sessionId = sessionId,
        title = title,
        subtitle = (listOfNotNull(seriesTitle?.takeIf { it.isNotBlank() }) + code).joinToString(" · ").ifBlank { null },
        isPlaying = isPlaying && !isPaused,
        isLoading = isLoading || (awaitingFirstFrame && error == null),
        isBuffering = isBuffering || (awaitingFirstFrame && error == null),
        currentTime = position,
        duration = duration,
        audioTracks = tracks.audio(this),
        subtitleTracks = tracks.subtitles(this, labelResources),
        selectedAudioTrackId = tracks.selectedAudioId(this),
        selectedSubtitleTrackId = tracks.selectedSubtitleId(this, labelResources),
        qualityOptions = videoQualities.map { it.toSiloCastQualityOption() },
        activeQualityId = siloCastActiveQualityId(videoQualities),
        isQualitySwitching = false,
        playbackSpeed = playbackSpeed,
        // Wire values are tvOS VideoGravity raw values: fit, fill, stretch.
        videoGravity = when (videoFillMode) {
            VideoFillMode.Fit -> "fit"
            VideoFillMode.Zoom -> "fill"
            VideoFillMode.Stretch -> "stretch"
        },
        hdrEnabled = hdrEnabled,
        supportsVideoGravity = true,
        // Remotes no longer offer the toggle (Apple dropped it too); the key
        // stays on the wire because older remotes require it.
        supportsHDRToggle = false,
        subtitleSyncMs = subtitleDelayMs,
        subtitlePosition = subtitleAppearance.position.toSiloCastPositionValue(),
        supportsSubtitleDelay = committedSubtitleIdentity !is SubtitleIdentity.ServerBurnIn,
        supportsSubtitlePosition = tvSubtitleAppearanceApplicability(committedSubtitleIdentity).geometryApplies,
        volume = volumeState.volume,
        isMuted = volumeState.isMuted,
        // A shuffle replaces the series order: the remote offers no sequential next.
        hasNextEpisode = nextEpisode != null && shuffle == null,
        nextEpisodeTitle = nextEpisode?.title?.takeIf { shuffle == null },
        error = error,
    )
}

private fun VideoQualityOption.toSiloCastQualityOption(): SiloCastQualityOption =
    SiloCastQualityOption(
        id = id,
        label = label,
        detail = resolution,
    )

private val KEYS_WORKING_WHILE_MOVING = setOf(
    KeyEvent.KEYCODE_VOLUME_UP,
    KeyEvent.KEYCODE_VOLUME_DOWN,
    KeyEvent.KEYCODE_VOLUME_MUTE,
    KeyEvent.KEYCODE_MEDIA_PLAY,
    KeyEvent.KEYCODE_MEDIA_PAUSE,
    KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
    KeyEvent.KEYCODE_HEADSETHOOK,
)

// Apple SubtitlePositionPreset raw values: "bottom", "lower-third", "top".
private fun SubtitlePositionPreset.toSiloCastPositionValue(): String = when (this) {
    SubtitlePositionPreset.Top -> "top"
    SubtitlePositionPreset.LowerThird -> "lower-third"
    SubtitlePositionPreset.Bottom -> "bottom"
}

private fun String.toSiloCastVideoFillMode(): VideoFillMode =
    when (trim().lowercase()) {
        "zoom", "crop", "fill" -> VideoFillMode.Zoom
        "stretch" -> VideoFillMode.Stretch
        else -> VideoFillMode.Fit
    }

private fun String.toSiloCastSubtitlePosition(): SubtitlePositionPreset {
    when (trim().lowercase()) {
        "top" -> return SubtitlePositionPreset.Top
        "lower-third", "lower_third", "lowerthird" -> return SubtitlePositionPreset.LowerThird
        "bottom" -> return SubtitlePositionPreset.Bottom
    }
    val numeric = toDoubleOrNull() ?: return SubtitlePositionPreset.Bottom
    return if (numeric <= 1.0) {
        when {
            numeric <= 0.33 -> SubtitlePositionPreset.Top
            numeric <= 0.75 -> SubtitlePositionPreset.LowerThird
            else -> SubtitlePositionPreset.Bottom
        }
    } else {
        when {
            numeric <= 33.0 -> SubtitlePositionPreset.Top
            numeric <= 80.0 -> SubtitlePositionPreset.LowerThird
            else -> SubtitlePositionPreset.Bottom
        }
    }
}

/** The playback clock, holding on [pendingSeekSec] (an unanswered room seek) while it is set. */
@Composable
private fun TvPlayerClockScope(
    viewModel: TvPlayerViewModel,
    pendingSeekSec: Double? = null,
    content: @Composable (PlaybackClock) -> Unit,
) {
    val clock by viewModel.playbackClock.collectAsState()
    content(pendingSeekSec?.let { clock.copy(position = it) } ?: clock)
}

/** Which form of a skip pill is on screen: null when none, else timed or untimed. */
private enum class SkipPillForm { Timed, Untimed }

private val IntroAutoSkipState.pillForm: SkipPillForm?
    get() = when {
        isTimed -> SkipPillForm.Timed
        isVisible -> SkipPillForm.Untimed
        else -> null
    }

/**
 * Remembers which form of a pill held focus and, when the pill hides or
 * changes form while holding it, calls [refocus]: the focus leaves with the
 * pill, and the untimed pill never inherits the timed pill's focus. Returns
 * the pill's focus callback (true while it, or something in it, has focus).
 */
@Composable
private fun rememberRefocusWhenPillChanges(
    form: SkipPillForm?,
    refocus: suspend () -> Unit,
): (Boolean) -> Unit {
    val latestForm by rememberUpdatedState(form)
    val latestRefocus by rememberUpdatedState(refocus)
    // The form that held focus, or null when the pill does not hold it.
    var focusedForm by remember { mutableStateOf<SkipPillForm?>(null) }
    LaunchedEffect(form) {
        val held = focusedForm ?: return@LaunchedEffect
        if (held == form) return@LaunchedEffect
        focusedForm = null
        latestRefocus()
    }
    return remember {
        { focused ->
            if (focused) {
                focusedForm = latestForm
            } else if (latestForm == focusedForm) {
                // Focus moved off a pill that stays up (or a menu covered it).
                focusedForm = null
            }
        }
    }
}

/**
 * The overlay layer stacked above the player surface: lifecycle notice, remote
 * message toast, Watch Party indicator, the Up Next
 * surface, the intro auto-skip banner, and the loading spinner.
 *
 * Split out of [TvPlayerScreen] to keep that composable's generated method
 * within ART's JIT limit. Past it the method is never compiled, so the whole
 * player screen runs interpreted and the runtime logs "Method exceeds compiler
 * instruction limit" on every recomposition — roughly once a second during
 * playback.
 */
@Composable
private fun TvPlayerOverlays(
    isInPictureInPictureMode: Boolean,
    notice: PlayerNotice?,
    subtitleSyncNotice: StateFlow<SubtitleSyncNotice?>,
    remoteMessage: RemoteMessage?,
    roomSnapshot: RoomSnapshot?,
    roomActive: Boolean,
    showControls: Boolean,
    hudOpen: Boolean,
    /** Info is open at the top of the screen. */
    hudShowsInfo: Boolean = false,
    /** How far an open menu reaches in from the right, its side in every language. */
    hudMenuClearance: Dp = 0.dp,
    showNextUp: Boolean,
    nextEpisode: NextEpisodeState?,
    nextUpLookup: TvNextUpLookup,
    finishedTitle: String?,
    finishedIsEpisode: Boolean,
    nextUpVideoEnded: Boolean,
    nextUpStartFailure: TvNextUpStartFailure?,
    nextUpEarlyEnd: EarlyEndReason?,
    nextUpCountdownSeconds: Int?,
    nextUpCountdownTotalSeconds: Int,
    shuffle: TvShuffleUiState?,
    autoPlayNextEnabled: Boolean,
    introSkipState: IntroAutoSkipState,
    /** The recap and credits pill, as displayed, and which of the two it skips. */
    segmentSkipState: IntroAutoSkipState,
    segmentSkipKind: ManualMarkerKind?,
    onSegmentPromptSelect: () -> Unit,
    segmentSkipCountdownRun: Int,
    segmentSkipTimerRunning: Boolean,
    /** Left/Right on a focused skip pill; see [TvIntroAutoSkipBanner]'s onSeek. */
    onSkipPillSeek: (direction: Int, hold: Boolean) -> Unit,
    /** Whether each skip pill holds focus, so focus can be placed when it hides. */
    onIntroPillFocusChanged: (Boolean) -> Unit,
    onMarkerPillFocusChanged: (Boolean) -> Unit,
    /** Bumps when the pill's timer (re)starts, so its fill re-anchors. */
    introSkipCountdownRun: Int,
    /** False while the pill is up but its timer is frozen by a pause. */
    introSkipTimerRunning: Boolean,
    introSkipTotalSeconds: Int,
    /** False while a scrub owns focus — see TvIntroAutoSkipBanner.mayTakeFocus. */
    introBannerMayTakeFocus: Boolean,
    /** True only while the video branch is composed — not loading, not errored. */
    videoActive: Boolean,
    /** Playback is waiting on a load, a rebuffer or a reconnect. */
    loading: Boolean,
    sleepTimerState: SleepTimerState,
    onPlayNextNow: () -> Unit,
    onKeepWatching: () -> Unit,
    onPickAnother: () -> Unit,
    onStopShuffling: () -> Unit,
    onToggleAutoPlayNext: () -> Unit,
    onExitPlayback: () -> Unit,
    onNextUpVideoBoundsChanged: (Rect) -> Unit,
    onIntroPromptSelect: () -> Unit,
    onDeckItems: List<TvOnDeckItem> = emptyList(),
    onPlayOnDeckItem: (TvOnDeckItem) -> Unit = {},
    /** Watch Party: the lower rung offered after repeated stalls, or null. */
    qualityOfferLabel: String? = null,
    bufferingPill: BufferingQualityPill = BufferingQualityPill.Hidden,
    bufferingCountdownRun: Int = 0,
    bufferingTimerRunning: Boolean = false,
    onBufferingLower: () -> Unit = {},
    onBufferingKeep: () -> Unit = {},
    onBufferingRestore: () -> Unit = {},
    onBufferingPillFocusChanged: (TvBufferingPillAction?) -> Unit = {},
) {
        val spinnerVisible = rememberPlayerSpinnerVisible(loading && !isInPictureInPictureMode)

        // Lifecycle-driven notice toast (top-start). Slides in for outage
        // recovery, fades out when the lifecycle clears the notice. The
        // buffering-quality pill sits under it in the same anchor, and like
        // the intro pill is not composed while a menu (the HUD, Up Next) is up.
        if (!isInPictureInPictureMode) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(top = 32.dp, start = 32.dp),
                contentAlignment = Alignment.TopStart,
            ) {
                TvPlayerNoticeOverlay(
                    notice = notice,
                    bufferingPill = if (hudOpen || showNextUp) BufferingQualityPill.Hidden else bufferingPill,
                    bufferingCountdownRun = bufferingCountdownRun,
                    bufferingTimerRunning = bufferingTimerRunning,
                    // The same rule as the intro pill: the scrubber commits
                    // its seek on focus loss.
                    bufferingPillMayTakeFocus = introBannerMayTakeFocus,
                    onBufferingLower = onBufferingLower,
                    onBufferingKeep = onBufferingKeep,
                    onBufferingRestore = onBufferingRestore,
                    onBufferingPillFocusChanged = onBufferingPillFocusChanged,
                )
            }
        }

        // Subtitle sync card (top-end): follows a sync this viewer started.
        // Never focusable. The HUD's Timing row shows the same state and its
        // tabs sit where the card would, so the card waits for the HUD to close.
        if (!isInPictureInPictureMode) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(top = 32.dp, end = 32.dp)
                    .zIndex(9f),
                contentAlignment = Alignment.TopEnd,
            ) {
                val syncNotice by subtitleSyncNotice.collectAsState()
                TvSubtitleSyncCard(notice = syncNotice.takeUnless { hudOpen })
            }
        }

        // Remote command notice or player message (top-center), shown a few
        // seconds regardless of controls visibility.
        if (!isInPictureInPictureMode) remoteMessage?.let { message ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(top = 48.dp)
                    .zIndex(10f),
                contentAlignment = Alignment.TopCenter,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier
                        .widthIn(max = 640.dp)
                        .background(
                            color = Color.Black.copy(alpha = 0.82f),
                            shape = RoundedCornerShape(12.dp),
                        )
                        .padding(horizontal = 24.dp, vertical = 14.dp),
                ) {
                    message.notice?.let { notice ->
                        Text(
                            text = notice.title.text(),
                            color = Color.White,
                            style = MaterialTheme.typography.titleLarge,
                            textAlign = TextAlign.Center,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    // The server lets a message run to 2,048 characters.
                    Text(
                        text = message.notice?.text?.text()
                            ?: message.textRes?.let { stringResource(it) }
                            ?: tvPlayerMessageText(message.text),
                        color = Color.White,
                        style = MaterialTheme.typography.titleMedium,
                        textAlign = TextAlign.Center,
                        maxLines = 8,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        // Watch Party indicator (top-end so it doesn't collide with the
        // top-start lifecycle notice): member count and, for the host, the
        // party code. Only shown while the idle overlay is up. Waiting and
        // catching-up status is the party status overlay's job.
        val snapshot = roomSnapshot
        if (!isInPictureInPictureMode && roomActive && snapshot != null && showControls && !hudOpen) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(top = 32.dp, end = 32.dp),
                contentAlignment = Alignment.TopEnd,
            ) {
                TvRoomIndicator(
                    memberCount = snapshot.memberCount,
                    joinCode = snapshot.code.takeIf { snapshot.selfCanManageRoom && it.isNotBlank() },
                )
            }
        }

        // Top-right sleep-timer countdown chip, mirroring tvOS statusColumn.
        // The sleep countdown is ambient rather than urgent, so it yields the
        // corner to the HUD and Up Next instead of competing with them.
        val sleepRemaining = (sleepTimerState as? SleepTimerState.Active)?.remainingSeconds
        if (!isInPictureInPictureMode && videoActive && sleepRemaining != null && !hudOpen && !showNextUp) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(top = 64.dp, end = 80.dp),
                contentAlignment = Alignment.TopEnd,
            ) {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(percent = 50))
                        .background(TvPlayerChrome.PillGlass)
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    androidx.tv.material3.Icon(
                        imageVector = Icons.Filled.Bedtime,
                        contentDescription = null,
                        tint = Color.White.copy(alpha = 0.85f),
                        modifier = Modifier.size(16.dp),
                    )
                    androidx.tv.material3.Text(
                        text = formatSleepCountdown(sleepRemaining),
                        color = Color.White.copy(alpha = 0.85f),
                        style = androidx.tv.material3.MaterialTheme.typography.labelLarge,
                    )
                }
            }
        }

        // F2 / Up-Next end-of-playback surface. Replaces the old "Still
        // watching?" dialog: a 16:9 mini-player (the still-playing video,
        // visible behind a bordered frame) beside a next-episode panel with
        // Play Now / Keep Watching / Back and an auto-play countdown ring.
        if (!isInPictureInPictureMode) {
            if (showNextUp) {
                TvPlayerNextUpOverlay(
                    nextEpisode = nextEpisode,
                    lookup = nextUpLookup,
                    finishedTitle = finishedTitle,
                    finishedIsEpisode = finishedIsEpisode,
                    videoEnded = nextUpVideoEnded,
                    startFailure = nextUpStartFailure,
                    earlyEnd = nextUpEarlyEnd,
                    countdownSeconds = nextUpCountdownSeconds,
                    countdownTotalSeconds = nextUpCountdownTotalSeconds,
                    autoPlayEnabled = autoPlayNextEnabled,
                    onPlayNow = onPlayNextNow,
                    onKeepWatching = onKeepWatching,
                    onToggleAutoPlay = onToggleAutoPlayNext,
                    onBack = onExitPlayback,
                    onVideoBoundsChanged = onNextUpVideoBoundsChanged,
                    spinnerVisible = spinnerVisible,
                    shuffle = shuffle,
                    onPickAnother = onPickAnother,
                    onStopShuffling = onStopShuffling,
                    onDeckItems = onDeckItems,
                    onPlayOnDeckItem = onPlayOnDeckItem,
                )
            }
        }

        // Intro skip pill (bottom-end, above the transport cluster).
        // It must remain visible even when transport controls auto-hide; D-pad
        // Center routes straight to the pill's Select while it is showing, so
        // the viewer does not need a first click just to reveal UI.
        // Bottom inset (200dp) clears the transport cluster + scrubber column.
        if (!isInPictureInPictureMode) {
            if (!hudOpen && !showNextUp) {
                // Sits above the transport cluster while controls are up and
                // drops toward the corner when they hide.
                val introSkipBottomInset by animateDpAsState(
                    targetValue = if (showControls) 200.dp else 56.dp,
                    animationSpec = tween(durationMillis = 220),
                    label = "introSkipBottomInset",
                )
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(bottom = introSkipBottomInset, end = 32.dp),
                    contentAlignment = Alignment.BottomEnd,
                ) {
                    TvIntroAutoSkipBanner(
                        modifier = Modifier.onFocusChanged { onMarkerPillFocusChanged(it.hasFocus) },
                        state = segmentSkipState,
                        onSelect = onSegmentPromptSelect,
                        onSeek = onSkipPillSeek,
                        totalSeconds = introSkipTotalSeconds,
                        countdownRun = segmentSkipCountdownRun,
                        timerRunning = segmentSkipTimerRunning,
                        mayTakeFocus = introBannerMayTakeFocus,
                        skipLabel = stringResource(
                            if (segmentSkipKind == ManualMarkerKind.Recap) {
                                CommonR.string.marker_skipRecap
                            } else {
                                CommonR.string.marker_skipCredits
                            },
                        ),
                    )
                    TvIntroAutoSkipBanner(
                        modifier = Modifier.onFocusChanged { onIntroPillFocusChanged(it.hasFocus) },
                        state = introSkipState,
                        onSelect = onIntroPromptSelect,
                        onSeek = onSkipPillSeek,
                        totalSeconds = introSkipTotalSeconds,
                        countdownRun = introSkipCountdownRun,
                        timerRunning = introSkipTimerRunning,
                        // Not while the viewer is working the timeline: the
                        // scrubber commits its seek on focus loss, so taking
                        // focus here would land a seek they never confirmed.
                        mayTakeFocus = introBannerMayTakeFocus,
                    )
                }
            }
        }

        // Watch Party quality offer (bottom-start, clear of the intro pill).
        // OK takes it and Back dismisses it, both through the remote bridge.
        if (!isInPictureInPictureMode && qualityOfferLabel != null) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(bottom = 56.dp, start = 32.dp),
                contentAlignment = Alignment.BottomStart,
            ) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(percent = 50))
                        .background(Color.Black.copy(alpha = 0.72f))
                        .padding(horizontal = 20.dp, vertical = 10.dp),
                ) {
                    Text(
                        text = stringResource(CommonR.string.buffering_watchPartyOffer, qualityOfferLabel),
                        color = Color.White,
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            }
        }

        // The loading spinner, centered on the picture whether the controls
        // show or not; the transport sits at the bottom, clear of it. It stays
        // up through the HUD, where a Dolby Vision toggle reloads with the HUD
        // still open. It centers in the band below Info (top 30dp, about 250dp
        // tall) and beside an open menu, instead of under either. Up Next
        // draws it in its own video frame.
        if (spinnerVisible && !showNextUp) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .absolutePadding(top = if (hudShowsInfo) 290.dp else 0.dp, right = hudMenuClearance),
                contentAlignment = Alignment.Center,
            ) {
                TvPlayerLoadingSpinner()
            }
        }
}

/** The player's one loading indicator: a plain spinner with no label. Screen readers hear "Loading". */
@Composable
private fun TvPlayerLoadingSpinner() {
    val loading = stringResource(CommonR.string.common_loading)
    CircularProgressIndicator(
        color = TvPlayerChrome.Paper,
        strokeWidth = 4.dp,
        modifier = Modifier
            .size(64.dp)
            .semantics { contentDescription = loading },
    )
}

/**
 * A player error or notice in the interface language when the player wrote it
 * ([TvPlayerErrors]); text from the server or the shared module as it is.
 */
@Composable
internal fun tvPlayerMessageText(message: String): String {
    return LocalResources.current.tvPlayerMessage(message)
}

/** [tvPlayerMessageText] outside composition, for a toast. */
internal fun android.content.res.Resources.tvPlayerMessage(message: String): String {
    TvPlayerErrors.res(message)?.let { return getString(it) }
    TvSubtitleFailure.messageFor(message)?.let { return getString(it) }
    val (id, detail) = TvPlayerErrors.prefixed(message) ?: return message
    return getString(id, TvPlayerErrors.res(detail)?.let { getString(it) } ?: detail)
}

/**
 * The error screen's text: the catalog string a shared producer named for
 * exactly this [error] ([errorRes]), else [tvPlayerMessageText].
 */
@Composable
private fun tvPlayerErrorText(error: String, errorRes: TvPlayerErrorRes?): String =
    if (errorRes != null && errorRes.message == error) stringResource(errorRes.res) else tvPlayerMessageText(error)

/** Why the next item did not start and what the viewer can do now, worded as on Apple TV. */
@Composable
private fun tvStartFailureText(failure: TvNextUpStartFailure, shuffling: Boolean, hasOnDeck: Boolean): String {
    if (shuffling) return stringResource(CommonR.string.upNext_nextPickFailed)
    // This reason says no more than the sentence around it.
    if (failure.message == TvPlayerErrors.PLAYBACK_FAILED) return stringResource(CommonR.string.upNext_startFailed)
    // "Failed to start playback: " would say the same twice.
    val reason = failure.res?.let { stringResource(it) }
        ?: tvPlayerMessageText(failure.message.removePrefix(TvPlayerErrors.START_FAILED_PREFIX))
    return stringResource(
        if (hasOnDeck) CommonR.string.upNext_startFailedWithErrorOnDeck else CommonR.string.upNext_startFailedWithError,
        reason,
    )
}

/** An On Deck card's second line: "S2·E5 — Title" for an episode, else the year. */
@Composable
private fun tvOnDeckSubtitle(item: TvOnDeckItem): String? {
    val season = item.seasonNumber
    val episode = item.episodeNumber
    if (season == null || episode == null) return item.year?.let { LocaleFormat.integer(it, currentNumberLocale()) } ?: item.subtitle
    val code = EpisodeLabel.text(season, episode, item.episodeLabels, item.airDate, EpisodeCodeStyle.Dotted).text()
    return code + (item.subtitle?.let { " — ${bidiIsolated(it, isRightToLeftText())}" } ?: "")
}

/**
 * Lifts text cues so they sit at least [reachPx] above the bottom of the
 * screen, clear of the controls; 0 clears the lift. ASS shrinks to fit
 * above them (see [SubtitleManager.liftTextCues]).
 */
private fun liftSubtitlesClearOfControls(
    subtitleManager: SubtitleManager,
    subtitleView: androidx.media3.ui.SubtitleView,
    reachPx: Int,
) {
    val liftPx = if (reachPx > 0) {
        val location = IntArray(2)
        subtitleView.getLocationInWindow(location)
        val belowView = subtitleView.rootView.height - (location[1] + subtitleView.height)
        (reachPx - belowView).coerceIn(0, subtitleView.height / 2)
    } else {
        0
    }
    subtitleManager.liftTextCues(subtitleView, liftPx)
}

/** The playing audio track's language: the title's own track, which a transcode's stream may not name. */
private fun TvPlayerViewModel.UiState.playingAudioLanguage(): String? {
    val file = fileVersions.firstOrNull { it.fileId == (selectedFileId ?: mediaFileId) }
    val ordinal = desiredAudioOrdinal ?: playbackPlan?.selectedTracks?.audioIndex ?: 0
    return file?.audioTracks?.getOrNull(ordinal)?.language ?: audioTracks.firstOrNull { it.isSelected }?.language
}
