@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package org.siloserver.silo.tv.ui.screens.audiobook

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import android.content.ComponentName
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.FormatListBulleted
import androidx.compose.material.icons.filled.Bedtime
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import org.koin.compose.koinInject
import org.siloserver.silo.audiobook.audiobookChapterLabel
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.common.player.ActivePlayerHolder
import org.siloserver.silo.common.player.chapterPlaying
import org.siloserver.silo.common.player.mediaMetadata
import org.siloserver.silo.audiobook.AudiobookChapters
import org.siloserver.silo.common.audiobook.AudioPlayerBackground
import org.siloserver.silo.common.audiobook.AudiobookText
import org.siloserver.silo.common.audiobook.rememberAudioCoverPalette
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.ui.components.DefaultArtworkKind
import org.siloserver.silo.common.player.AudiobookPlayerViewModel
import org.siloserver.silo.common.player.SiloPlaybackService
import org.siloserver.silo.model.catalog.VersionChapter
import org.siloserver.silo.tv.ui.components.TvErrorScreen
import org.siloserver.silo.tv.ui.components.TvPoster
import org.siloserver.silo.tv.ui.focus.TvFocusAcquisitionBudgetMillis
import org.siloserver.silo.tv.ui.focus.TvObservedFocusResult
import org.siloserver.silo.tv.ui.focus.requestFocusUntilObserved
import org.siloserver.silo.tv.ui.focus.tvFocusSuppressed
import com.google.common.util.concurrent.MoreExecutors
import kotlinx.coroutines.delay
import org.koin.compose.viewmodel.koinViewModel
import kotlinx.coroutines.Job
import org.siloserver.silo.tv.cast.TvSiloCastReceiver
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import org.siloserver.silo.common.R as CommonR
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.text.style.TextOverflow
import org.siloserver.silo.common.player.errorText
import org.siloserver.silo.common.player.skipIntervalErrorText
import org.siloserver.silo.tv.ui.theme.LeftToRight
import org.siloserver.silo.tv.ui.theme.inLayout

private enum class AudiobookPanel { None, Chapters, Speed, Sleep, More, Skip, Bookmarks, About }

private const val TvAudiobookTransportFocusRetryDelayMillis = 60L

private val TvAudiobookTransportFocusMaxAttempts =
    (TvFocusAcquisitionBudgetMillis / TvAudiobookTransportFocusRetryDelayMillis).toInt()

/**
 * 10-foot, D-pad audiobook player for Android TV. A thin focus/layout view over
 * the SHARED [AudiobookPlayerViewModel] (android-shared) — no chapter / sleep /
 * speed / playback logic is duplicated here. Binds a Media3 [MediaController] to
 * the shared [SiloPlaybackService] exactly like the phone screen and the
 * video [org.siloserver.silo.tv.ui.screens.player.TvPlayerScreen].
 */
@Composable
fun TvAudiobookPlayerScreen(
    onExit: () -> Unit,
    viewModel: AudiobookPlayerViewModel = koinViewModel(),
) {
    val state by viewModel.uiState.collectAsState()
    // A seek that failed leaves the book playing, with its controls.
    val hasStopped = state.error != null && state.streamUrl == null
    val currentChapterIndex by viewModel.currentChapterIndex.collectAsState()
    val chapterCountLabel by viewModel.chapterCountLabel.collectAsState()
    val hasNextChapter by viewModel.hasNextChapter.collectAsState()
    val sleepChoice by viewModel.sleepTimerChoice.collectAsState()
    val context = LocalContext.current

    var controller by remember { mutableStateOf<MediaController?>(null) }
    // The activity can show a refused start without ever owning the shared player.
    fun Player.holdsBook(): Boolean = currentMediaItem?.mediaId == viewModel.mediaId
    fun bookController(): MediaController? = controller?.takeIf { it.holdsBook() }
    // The controller sees the book as the lock screen does, in whole-book time
    // (SeekIntervalForwardingPlayer). The loaded file's own time, and seeks in
    // it, go to the engine.
    val activePlayer: ActivePlayerHolder = koinInject()
    fun bookEngine(): Player? = activePlayer.player.value?.takeIf { it.holdsBook() }
    val chapterName = state.chapterPlaying(currentChapterIndex)
        ?.let { audiobookChapterLabel(currentChapterIndex, it.title).text() }
    val metadata = state.mediaMetadata(currentChapterIndex, chapterName)
    var activePanel by remember { mutableStateOf(AudiobookPanel.None) }
    var exitRequested by remember { mutableStateOf(false) }
    val playPauseFocus = remember { FocusRequester() }
    val speedChipFocus = remember { FocusRequester() }
    val errorFocus = remember { FocusRequester() }
    var errorHasFocus by remember { mutableStateOf(false) }

    // MediaController binds async to the shared service — the same one the video
    // player uses, so a single MediaSession owns foreground audio.
    DisposableEffect(context) {
        val token = SessionToken(context, ComponentName(context, SiloPlaybackService::class.java))
        val future = MediaController.Builder(context, token).buildAsync()
        future.addListener(
            {
                if (future.isDone && !future.isCancelled) {
                    controller = runCatching { future.get() }.getOrNull()
                }
            },
            MoreExecutors.directExecutor(),
        )
        onDispose {
            controller?.let { c ->
                if (c.holdsBook()) runCatching { c.pause(); c.stop(); c.clearMediaItems() }
                c.release()
            }
            controller = null
            if (!future.isDone) future.cancel(true)
        }
    }

    // Wire the stream URL into Media3 once the controller + URL resolve; rebuild
    // on URL change. Resume-on-open seeks to the saved position before play.
    var preparedUrl by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(controller, state.streamUrl) {
        if (exitRequested) return@LaunchedEffect
        val c = controller ?: return@LaunchedEffect
        val url = viewModel.uiState.value.streamUrl ?: return@LaunchedEffect
        // Prepare each distinct stream once; a re-run with the same url (e.g.
        // controller rebind) must not reset the resume position to 0:00.
        if (url == preparedUrl && c.holdsBook()) return@LaunchedEffect
        val mediaItem = MediaItem.Builder()
            .setMediaId(viewModel.mediaId)
            .setUri(url)
            .setMediaMetadata(metadata)
            .build()
        // Resume position goes on the media item's start position, not a
        // post-prepare seekTo (which is dropped before the timeline window is
        // known, leaving the book at 0:00).
        val resume = viewModel.resumePositionSeconds.value
        val startMs = ((resume ?: 0.0).coerceAtLeast(0.0) * 1000).toLong()
        c.setMediaItem(mediaItem, startMs)
        c.prepare()
        if (resume != null && resume > 0) viewModel.consumeResumePosition()
        // The view model's pause intent decides, not the mount: a chapter picked
        // while paused can load another file, and the book stays paused there.
        c.playWhenReady = !viewModel.uiState.value.isPaused
        preparedUrl = url
    }

    // Name the chapter as it changes. Only the metadata is new, so the engine
    // keeps playing the stream it has.
    LaunchedEffect(controller, metadata, preparedUrl) {
        val engine = bookEngine() ?: return@LaunchedEffect
        val item = engine.currentMediaItem ?: return@LaunchedEffect
        if (item.localConfiguration?.uri?.toString() != state.streamUrl || item.mediaMetadata == metadata) {
            return@LaunchedEffect
        }
        engine.replaceMediaItem(engine.currentMediaItemIndex, item.buildUpon().setMediaMetadata(metadata).build())
    }

    LaunchedEffect(controller, state.isPaused) {
        if (state.isPaused) viewModel.flushPosition()
    }
    val siloCastReceiver: TvSiloCastReceiver = koinInject()
    // Leaving ends the session before the screen is gone, which then finds nothing left to end.
    val sessionStop = remember { mutableStateOf<Job?>(null) }
    val leave by rememberUpdatedState {
        exitRequested = true
        viewModel.flushPosition()
        sessionStop.value = viewModel.stopPlaybackSession() ?: sessionStop.value
        onExit()
    }
    DisposableEffect(Unit) {
        // Back can have left already, with the server yet to answer. Leaving twice would close the screen below.
        val registration = siloCastReceiver.registerBook { if (!exitRequested) leave() }
        onDispose {
            viewModel.flushPosition()
            val stop = viewModel.stopPlaybackSession() ?: sessionStop.value
            if (stop == null) registration.close() else stop.invokeOnCompletion { registration.close() }
        }
    }

    DisposableEffect(controller) {
        val c = controller
        if (c == null) {
            onDispose { }
        } else {
            val listener = object : Player.Listener {
                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    if (c.holdsBook()) viewModel.onPlayingChanged(isPlaying)
                }

                // Pause intent — distinct from transient buffering. Without
                // this a seek's rebuffer would latch the book paused.
                override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                    if (c.holdsBook()) viewModel.onPauseStateChanged(!playWhenReady)
                }

                override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                    if (c.holdsBook()) viewModel.onPlayerError(error)
                }
            }
            c.addListener(listener)
            onDispose { runCatching { c.removeListener(listener) } }
        }
    }

    // 4 Hz position poll (MediaController doesn't push position updates). The
    // current stream URI rides along so the VM can tie cross-part settle to
    // stream identity, not just engine time.
    LaunchedEffect(controller) {
        while (true) {
            bookEngine()?.let {
                viewModel.onPositionChanged(
                    it.currentPosition / 1000.0,
                    it.currentMediaItem?.localConfiguration?.uri?.toString(),
                    isLoaded = it.playbackState == Player.STATE_READY || it.playbackState == Player.STATE_ENDED,
                )
            }
            delay(250)
        }
    }
    LaunchedEffect(controller, state.isPaused, preparedUrl) { bookController()?.playWhenReady = !state.isPaused }
    LaunchedEffect(controller, state.playbackSpeed, preparedUrl) {
        bookController()?.playbackParameters = PlaybackParameters(state.playbackSpeed)
    }

    // Initial / restored focus lands on play/pause when no panel is open.
    //
    // Observed, because both moments this covers request focus at a target that
    // may not be focusable yet: on first load the transport is composed in the
    // same pass, and on panel close the panel is still being torn down. A
    // one-shot request that lands early is silently dropped, and with the
    // covered controls suppressed while a panel is open there is nothing else
    // holding focus to fall back on — the screen would simply go dead.
    var transportHasFocus by remember { mutableStateOf(false) }
    // Set when an open panel reports that it could not take focus. Suppressing
    // the player behind a panel that then holds no focus is worse than the
    // escape this whole change is about, so that case hands the player back.
    var panelFocusFailed by remember(activePanel) { mutableStateOf(false) }
    LaunchedEffect(state.isLoading, hasStopped, activePanel, panelFocusFailed) {
        // The error branch replaces the transport entirely, so there is nothing
        // to acquire and retrying just burns the budget. Keyed, not just
        // guarded, so clearing an error re-runs acquisition.
        if (state.isLoading || hasStopped) return@LaunchedEffect
        // A panel that could not take focus has to CLOSE, not merely hand the
        // player back. Unsuppressing the transport while the panel and its
        // scrim are still drawn puts focus on controls the viewer cannot see —
        // D-pad and Select land behind the modal — and the escalation below
        // never rescues that, because it only fires when the transport also
        // fails to take focus. Closing first re-keys this effect against an
        // unobstructed player, which then acquires normally.
        if (activePanel != AudiobookPanel.None && panelFocusFailed) {
            activePanel = AudiobookPanel.None
            return@LaunchedEffect
        }
        if (activePanel != AudiobookPanel.None) return@LaunchedEffect
        if (transportHasFocus) return@LaunchedEffect
        val result = requestFocusUntilObserved(
            maxAttempts = TvAudiobookTransportFocusMaxAttempts,
            awaitAttempt = { delay(TvAudiobookTransportFocusRetryDelayMillis) },
            requestFocus = playPauseFocus::requestFocus,
            isFocused = { transportHasFocus },
        )
        // Last rung of the ladder. Handing the player back is only useful if
        // the player can actually take focus, and by here it has not: the panel
        // reported failure and the transport did not answer either. (Strictly
        // that says these two places lack focus, not that nothing anywhere has
        // it — but a panel that never took focus with the player suppressed
        // behind it leaves nothing else plausible.) Another request is not a
        // new idea at that point. The one remaining move that changes the tree
        // rather than re-asking the same question is dropping the overlay: it
        // removes the panel's containment and the scrim, and re-keys this
        // effect against an unobstructed player. That is also the terminating
        // step — with no panel open the branch cannot fire again, so this
        // escalates at most once.
        if (result != TvObservedFocusResult.Focused &&
            !transportHasFocus &&
            activePanel != AudiobookPanel.None
        ) {
            activePanel = AudiobookPanel.None
        }
    }

    // Back, Stop and the error screen's Back all leave the same way.
    val exitPlayer: () -> Unit = { leave() }

    BackHandler(enabled = true) {
        if (activePanel != AudiobookPanel.None) {
            activePanel = AudiobookPanel.None
        } else {
            exitPlayer()
        }
    }

    // A runtime failure can set `error` after playback is already up. That swaps
    // the whole content branch for TvErrorScreen, so an open panel would be left
    // floating over content it no longer belongs to. Close the panel with that
    // content and move focus to the error screen's actions.
    LaunchedEffect(hasStopped) {
        if (hasStopped) {
            activePanel = AudiobookPanel.None
            requestFocusUntilObserved(
                maxAttempts = TvAudiobookTransportFocusMaxAttempts,
                awaitAttempt = { delay(TvAudiobookTransportFocusRetryDelayMillis) },
                requestFocus = errorFocus::requestFocus,
                isFocused = { errorHasFocus },
            )
        }
    }

    // A skip-interval save message belongs to the open skip panel.
    LaunchedEffect(activePanel) {
        if (activePanel != AudiobookPanel.Skip) viewModel.clearSkipIntervalError()
    }

    // The panels are in-window overlays, so the player stays composed and
    // focusable behind them. Containment inside a panel cannot stop Select
    // reaching a covered transport button when focus never entered the panel,
    // and it cannot stop a panel row's Down walking into the pills below the
    // scrim — the covered controls have to leave the focus graph outright.
    val panelIsOpen = activePanel != AudiobookPanel.None
    val playerFocusSuppressed = panelIsOpen && !panelFocusFailed

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val metrics = tvAudiobookPlayerMetrics(maxWidth.value.toInt(), maxHeight.value.toInt())
        // Apple's AudioCoverPalette: the cover tints the backdrop, and its
        // most vivid color marks the progress and the current chapter.
        val palette = rememberAudioCoverPalette(state.coverUrl, fallbackAccent = TvAudiobookFallbackAccent)

        Box(modifier = Modifier.fillMaxSize()) {
            AudioPlayerBackground(
                palette = palette,
                isPlaying = !state.isPaused && state.streamUrl != null,
                baseColor = Color.Black,
                modifier = Modifier.fillMaxSize(),
            )
            when {
                state.isLoading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = Color.White)
                }
                hasStopped -> TvErrorScreen(
                    message = state.errorText().orEmpty(),
                    // The first button receives focus. Never change the path by
                    // accident when a stop arrives under a remote press.
                    onRetry = when {
                        state.offerSwitchToAutomatic -> exitPlayer
                        state.canRetryPlayback -> viewModel::retryPlayback
                        else -> null
                    },
                    retryLabel = stringResource(
                        if (state.offerSwitchToAutomatic) CommonR.string.common_back else CommonR.string.common_retry,
                    ),
                    secondaryActionLabel = stringResource(
                        if (state.offerSwitchToAutomatic) CommonR.string.player_error_switchToAutomatic else CommonR.string.common_back,
                    ),
                    onSecondaryAction = if (state.offerSwitchToAutomatic) viewModel::switchToAutomatic else exitPlayer,
                    // Requesting focus here lands on the screen's first button,
                    // so the remote has somewhere to start.
                    modifier = Modifier
                        .focusRequester(errorFocus)
                        .onFocusChanged { errorHasFocus = it.hasFocus },
                )
                else -> {
                    val layoutDirection = LocalLayoutDirection.current
                    val hasChapters = state.chapters.size > 1
                    val currentChapterLabel = tvAudiobookCurrentChapterLabel(
                        chapters = state.chapters,
                        currentChapterIndex = currentChapterIndex,
                        hasChapterLine = chapterCountLabel != null,
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(
                                start = metrics.horizontalPaddingDp.dp,
                                top = metrics.verticalPaddingDp.dp,
                                end = metrics.horizontalPaddingDp.dp,
                                bottom = metrics.verticalPaddingDp.dp,
                            ),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TvPoster(
                            imageUrl = state.coverUrl,
                            contentDescription = state.title,
                            modifier = Modifier
                                .size(metrics.coverSizeDp.dp)
                                .shadow(metrics.coverShadowDp.dp, RoundedCornerShape(metrics.coverCornerRadiusDp.dp)),
                            cornerRadius = metrics.coverCornerRadiusDp.dp,
                            defaultArtwork = DefaultArtworkKind.Audiobook,
                        )
                        Spacer(Modifier.width(metrics.coverGapDp.dp))
                        Column(
                            modifier = Modifier
                                .fillMaxHeight()
                                .weight(1f),
                            verticalArrangement = Arrangement.Center,
                        ) {
                            Text(
                                text = stringResource(CommonR.string.audiobook_player_eyebrow),
                                style = MaterialTheme.typography.labelLarge,
                                color = Color.White.copy(alpha = 0.58f),
                                letterSpacing = 2.sp,
                            )
                            Spacer(Modifier.height(metrics.eyebrowGapDp.dp))
                            Text(
                                state.title,
                                style = if (metrics.compact) {
                                    MaterialTheme.typography.headlineMedium
                                } else {
                                    MaterialTheme.typography.headlineLarge
                                },
                                color = Color.White,
                                maxLines = 2,
                            )
                            (state.author ?: state.narrator)?.takeIf { it.isNotBlank() }?.let {
                                Text(
                                    it,
                                    style = if (metrics.compact) {
                                        MaterialTheme.typography.titleLarge
                                    } else {
                                        MaterialTheme.typography.headlineSmall
                                    },
                                    color = Color.White.copy(alpha = 0.62f),
                                    maxLines = 1,
                                )
                            }
                            if (currentChapterLabel.isNotBlank()) {
                                Spacer(Modifier.height(metrics.chapterGapDp.dp))
                                Text(
                                    text = AudiobookText.chapterLine(
                                        LocalResources.current,
                                        currentChapterLabel,
                                        state.chapterTimeLeftSeconds,
                                    ),
                                    style = MaterialTheme.typography.titleMedium,
                                    color = palette.accent.copy(alpha = 0.9f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Spacer(Modifier.height(metrics.progressTopGapDp.dp))
                            LeftToRight {
                                TvAudiobookProgressBar(
                                    positionSeconds = state.positionSeconds,
                                    durationSeconds = state.durationSeconds,
                                    playbackSpeed = state.playbackSpeed,
                                    chapterMarkers = state.chapters,
                                    accent = palette.accent,
                                    onSeek = viewModel::seekTo,
                                    focusSuppressed = playerFocusSuppressed,
                                    modifier = Modifier.focusProperties { down = playPauseFocus },
                                )
                                Spacer(Modifier.height(metrics.transportTopGapDp.dp))
                                TvAudiobookTransportRow(
                                    modifier = Modifier
                                        .focusProperties { down = speedChipFocus }
                                        .onFocusChanged { transportHasFocus = it.hasFocus },
                                    focusSuppressed = playerFocusSuppressed,
                                    // Pause intent, not transient isPlaying, so the icon
                                    // stays stable through a seek's rebuffer.
                                    isPlaying = !state.isPaused,
                                    chaptersEnabled = hasChapters,
                                    hasNextChapter = hasNextChapter,
                                    skipBackSeconds = state.skipBackSeconds,
                                    skipForwardSeconds = state.skipForwardSeconds,
                                    onPrevChapter = { viewModel.skipToPreviousChapter() },
                                    onSkipBack = { viewModel.skipBack() },
                                    onPlayPause = { viewModel.togglePlay() },
                                    onSkipForward = { viewModel.skipForward() },
                                    onNextChapter = { viewModel.skipToNextChapter() },
                                    playPauseFocus = playPauseFocus,
                                    buttonSize = metrics.transportButtonSizeDp.dp,
                                    primaryButtonWidth = metrics.transportPrimaryButtonWidthDp.dp,
                                    primaryButtonHeight = metrics.transportPrimaryButtonHeightDp.dp,
                                    buttonSpacing = metrics.transportButtonSpacingDp.dp,
                                )
                            }
                            Spacer(Modifier.height(metrics.utilityTopGapDp.dp))
                            TvAudiobookSecondaryControls(
                                modifier = Modifier.focusProperties {
                                    this.onExit = {
                                        when (requestedFocusDirection.inLayout(layoutDirection)) {
                                            FocusDirection.Up -> playPauseFocus.requestFocus()
                                            // After a wrapped line, the nearest button is in the row above.
                                            FocusDirection.Right -> cancelFocusChange()
                                        }
                                    }
                                },
                                focusSuppressed = playerFocusSuppressed,
                                speedLabel = tvAudiobookSpeedLabel(state.playbackSpeed),
                                sleepLabel = tvAudiobookSleepLabel(
                                    minutesLeft = state.sleepTimerMinutesLeft,
                                ),
                                showChapters = hasChapters,
                                focusRequester = speedChipFocus,
                                buttonHeight = metrics.utilityButtonHeightDp.dp,
                                buttonSpacing = metrics.utilityButtonSpacingDp.dp,
                                onSpeed = { activePanel = AudiobookPanel.Speed },
                                onSleep = { activePanel = AudiobookPanel.Sleep },
                                onChapters = { activePanel = AudiobookPanel.Chapters },
                                onMore = { activePanel = AudiobookPanel.More },
                                onStop = exitPlayer,
                            )
                        }
                    }
                }
            }

            when (activePanel) {
                AudiobookPanel.Chapters -> TvAudiobookChaptersPanel(
                    onFocusAcquisitionFailed = { panelFocusFailed = true },
                    chapters = state.chapters,
                    currentChapterIndex = currentChapterIndex,
                    onSelectChapter = { idx ->
                        state.chapters.getOrNull(idx)?.let { viewModel.jumpToChapter(it) }
                        activePanel = AudiobookPanel.None
                    },
                )
                AudiobookPanel.Speed -> TvAudiobookSpeedPanel(
                    onFocusAcquisitionFailed = { panelFocusFailed = true },
                    currentSpeed = state.playbackSpeed,
                    // Fine-adjust / presets apply live and stay open so the user
                    // can keep tuning; "Set as default" persists and closes.
                    onSelectSpeed = { viewModel.setSpeed(it) },
                    onSetDefault = { viewModel.setDefaultSpeed(it); activePanel = AudiobookPanel.None },
                )
                AudiobookPanel.Skip -> TvAudiobookSkipIntervalPanel(
                    onFocusAcquisitionFailed = { panelFocusFailed = true },
                    skipBackSeconds = state.skipBackSeconds,
                    skipForwardSeconds = state.skipForwardSeconds,
                    onSelectSkipBack = { viewModel.setSkipBackSeconds(it) },
                    onSelectSkipForward = { viewModel.setSkipForwardSeconds(it) },
                    choices = state.skipIntervalChoices,
                    profileWide = state.skipIntervalsProfileWide,
                    editable = state.skipIntervalsEditable,
                    errorMessage = state.skipIntervalErrorText(),
                )
                AudiobookPanel.Sleep -> TvAudiobookSleepPanel(
                    onFocusAcquisitionFailed = { panelFocusFailed = true },
                    currentChoice = sleepChoice,
                    chapterSecondsLeft = state.chapterTimeLeftSeconds,
                    onSelectSleep = { viewModel.applySleepTimer(it); activePanel = AudiobookPanel.None },
                )
                AudiobookPanel.More -> TvAudiobookMorePanel(
                    onFocusAcquisitionFailed = { panelFocusFailed = true },
                    skipLabel = tvAudiobookSkipLabel(
                        skipBackSeconds = state.skipBackSeconds,
                        skipForwardSeconds = state.skipForwardSeconds,
                    ),
                    showAbout = !state.overview.isNullOrBlank(),
                    onSkip = { activePanel = AudiobookPanel.Skip },
                    onBookmarks = { activePanel = AudiobookPanel.Bookmarks },
                    onAbout = { activePanel = AudiobookPanel.About },
                )
                AudiobookPanel.Bookmarks -> {
                    val bookmarks by viewModel.bookmarks.collectAsState()
                    TvAudiobookBookmarksPanel(
                        onFocusAcquisitionFailed = { panelFocusFailed = true },
                        bookmarks = bookmarks,
                        onAddCurrent = { viewModel.addBookmark() },
                        onJumpTo = { bookmark ->
                            viewModel.jumpToBookmark(bookmark)
                            activePanel = AudiobookPanel.None
                        },
                        onDelete = { viewModel.removeBookmark(it.id) },
                    )
                }
                AudiobookPanel.About -> TvAudiobookAboutPanel(
                    onFocusAcquisitionFailed = { panelFocusFailed = true },
                    overview = state.overview.orEmpty(),
                    // Same destination as Back from any panel, so the two ways
                    // out of About do not disagree.
                    onClose = { activePanel = AudiobookPanel.None },
                )
                AudiobookPanel.None -> Unit
            }
        }
    }
}

internal data class TvAudiobookPlayerMetrics(
    val compact: Boolean,
    val horizontalPaddingDp: Int,
    val verticalPaddingDp: Int,
    val coverSizeDp: Int,
    val coverGapDp: Int,
    val coverCornerRadiusDp: Int,
    val coverShadowDp: Int,
    val eyebrowGapDp: Int,
    val chapterGapDp: Int,
    val progressTopGapDp: Int,
    val transportTopGapDp: Int,
    val utilityTopGapDp: Int,
    val utilityButtonHeightDp: Int,
    val utilityButtonSpacingDp: Int,
    val transportButtonSizeDp: Int,
    val transportPrimaryButtonWidthDp: Int,
    val transportPrimaryButtonHeightDp: Int,
    val transportButtonSpacingDp: Int,
)

internal fun tvAudiobookPlayerMetrics(
    maxWidthDp: Int,
    maxHeightDp: Int,
): TvAudiobookPlayerMetrics {
    val compact = maxWidthDp <= 1100 || maxHeightDp <= 640
    return if (compact) {
        TvAudiobookPlayerMetrics(
            compact = true,
            // tvOS: a 620pt cover beside the controls, 90pt apart, on a 1920pt screen.
            coverSizeDp = 300,
            horizontalPaddingDp = 44,
            verticalPaddingDp = 38,
            coverGapDp = 44,
            coverCornerRadiusDp = 20,
            coverShadowDp = 22,
            eyebrowGapDp = 5,
            chapterGapDp = 10,
            progressTopGapDp = 12,
            transportTopGapDp = 12,
            utilityTopGapDp = 12,
            utilityButtonHeightDp = 42,
            utilityButtonSpacingDp = 10,
            transportButtonSizeDp = 68,
            transportPrimaryButtonWidthDp = 112,
            transportPrimaryButtonHeightDp = 58,
            transportButtonSpacingDp = 16,
        )
    } else {
        val horizontalPadding = 80
        val verticalPadding = 96
        val coverGap = 46
        val transportButton = 94
        val transportPrimaryWidth = 136
        val transportSpacing = 24
        // Four buttons, the wider play button, and the four gaps between them.
        val transportWidth = 4 * transportButton + transportPrimaryWidth + 4 * transportSpacing
        TvAudiobookPlayerMetrics(
            compact = false,
            // As large as tvOS's cover, but never so large that the transport
            // row loses width beside it or the cover outgrows the height.
            coverSizeDp = (maxWidthDp - 2 * horizontalPadding - coverGap - transportWidth)
                .coerceIn(312, 420)
                .coerceAtMost((maxHeightDp - 2 * verticalPadding).coerceAtLeast(312)),
            horizontalPaddingDp = horizontalPadding,
            verticalPaddingDp = verticalPadding,
            coverGapDp = coverGap,
            coverCornerRadiusDp = 24,
            coverShadowDp = 34,
            eyebrowGapDp = 10,
            chapterGapDp = 18,
            progressTopGapDp = 26,
            transportTopGapDp = 26,
            utilityTopGapDp = 24,
            utilityButtonHeightDp = 58,
            utilityButtonSpacingDp = 16,
            transportButtonSizeDp = transportButton,
            transportPrimaryButtonWidthDp = transportPrimaryWidth,
            transportPrimaryButtonHeightDp = 72,
            transportButtonSpacingDp = transportSpacing,
        )
    }
}

/** The accent before the cover is sampled, or for a cover with no color to take. */
private val TvAudiobookFallbackAccent = Color(0xFFEDEDED)

/** tvOS `.bordered` buttons: a translucent fill with white glyphs until focused. */
internal val TvAudiobookControlFill = Color.White.copy(alpha = 0.12f)
internal val TvAudiobookControlFocusedFill = Color(0xFFF2F2F2)

/** How long the remote rests before the timeline jumps to the previewed time. */
private const val TvAudiobookScrubCommitMillis = 900L

/**
 * Apple's tvOS `AudioScrubberSection`: one focus stop. Left and Right move a
 * preview by about a hundredth of the book, 10 to 60 seconds a press. Select,
 * a short rest or leaving the bar jumps there; Back drops the preview.
 */
@Composable
private fun TvAudiobookProgressBar(
    positionSeconds: Double,
    durationSeconds: Double,
    playbackSpeed: Float,
    chapterMarkers: List<VersionChapter>,
    accent: Color,
    onSeek: (Double) -> Unit,
    focusSuppressed: Boolean,
    modifier: Modifier = Modifier,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    var preview by remember { mutableStateOf<Double?>(null) }
    // Counts moves, so one that stays at the start or end of the book still restarts the rest.
    var moves by remember { mutableIntStateOf(0) }
    val shown = preview ?: positionSeconds
    val fraction = (shown / durationSeconds.coerceAtLeast(1.0)).coerceIn(0.0, 1.0).toFloat()
    val trackHeight by animateDpAsState(if (isFocused) 16.dp else 10.dp, tween(150), label = "abTimelineHeight")
    val positionLabel = stringResource(CommonR.string.player_progress_position)
    val positionState = stringResource(
        CommonR.string.player_progress_positionState,
        formatAudiobookTime(shown),
        formatAudiobookTime(durationSeconds),
    )

    fun commit() {
        preview?.let(onSeek)
        preview = null
    }

    LaunchedEffect(moves) {
        if (preview != null) {
            delay(TvAudiobookScrubCommitMillis)
            commit()
        }
    }
    // Composed after the screen's own handler, so it gets Back first.
    BackHandler(enabled = preview != null) { preview = null }

    Column(
        modifier
            .fillMaxWidth()
            .tvFocusSuppressed(focusSuppressed)
            .onFocusChanged { if (!it.isFocused) commit() }
            .focusable(interactionSource = interactionSource)
            .onPreviewKeyEvent { event ->
                when (event.key) {
                    Key.DirectionLeft, Key.DirectionRight -> {
                        if (event.type == KeyEventType.KeyDown && durationSeconds > 0) {
                            val step = (durationSeconds / 100).coerceIn(10.0, 60.0)
                            val move = if (event.key == Key.DirectionLeft) -step else step
                            // From the preview itself: a held key can repeat before the next frame.
                            preview = ((preview ?: positionSeconds) + move).coerceIn(0.0, durationSeconds)
                            moves++
                        }
                        true
                    }
                    Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> {
                        if (event.type == KeyEventType.KeyUp) commit()
                        true
                    }
                    else -> false
                }
            }
            .semantics {
                contentDescription = positionLabel
                stateDescription = positionState
                progressBarRangeInfo = ProgressBarRangeInfo(fraction, 0f..1f)
                // For TalkBack, which moves the bar with an action instead of the keys.
                if (durationSeconds > 0) {
                    setProgress { target ->
                        preview = null
                        onSeek(target.coerceIn(0f, 1f) * durationSeconds)
                        true
                    }
                }
            },
    ) {
        // Tall enough for the focused track, so focus doesn't move the labels.
        Box(Modifier.fillMaxWidth().height(16.dp), contentAlignment = Alignment.CenterStart) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(trackHeight)
                    .clip(CircleShape)
                    .background(Color.White.copy(alpha = if (isFocused) 0.28f else 0.16f)),
            ) {
                Box(
                    Modifier
                        .fillMaxWidth(fraction)
                        .fillMaxHeight()
                        .clip(CircleShape)
                        .background(Brush.horizontalGradient(listOf(accent.copy(alpha = 0.75f), accent))),
                )
                TvAudiobookChapterTicks(
                    chapters = chapterMarkers,
                    durationSeconds = durationSeconds,
                    modifier = Modifier.matchParentSize(),
                )
            }
        }
        Spacer(Modifier.height(11.dp))
        // The bar's own label reads both times.
        Row(
            Modifier.fillMaxWidth().clearAndSetSemantics {},
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            val timeLeft = AudiobookChapters.listeningTime(durationSeconds - shown, playbackSpeed)
            val style = MaterialTheme.typography.titleSmall
            val color = Color.White.copy(alpha = 0.62f)
            Text(formatAudiobookTime(shown), style = style, color = color)
            Text("-" + formatAudiobookTime(timeLeft), style = style, color = color)
        }
    }
}

@Composable
private fun TvAudiobookChapterTicks(
    chapters: List<VersionChapter>,
    durationSeconds: Double,
    modifier: Modifier = Modifier,
) {
    if (durationSeconds <= 0.0 || chapters.size <= 1) return

    Canvas(modifier = modifier) {
        chapters.drop(1).forEach { chapter ->
            val x = (size.width * (chapter.startSeconds / durationSeconds).coerceIn(0.0, 1.0)).toFloat()
            drawLine(
                color = Color.Black.copy(alpha = 0.45f),
                start = Offset(x, 0f),
                end = Offset(x, size.height),
                strokeWidth = 2f,
                cap = StrokeCap.Round,
            )
        }
    }
}

@Composable
private fun TvAudiobookSecondaryControls(
    speedLabel: String,
    sleepLabel: String,
    showChapters: Boolean,
    onSpeed: () -> Unit,
    onSleep: () -> Unit,
    onChapters: () -> Unit,
    onMore: () -> Unit,
    onStop: () -> Unit,
    modifier: Modifier = Modifier,
    focusRequester: FocusRequester? = null,
    focusSuppressed: Boolean = false,
    buttonHeight: Dp = 58.dp,
    buttonSpacing: Dp = 16.dp,
) {
    // Wraps, as a long speed or translated labels can need more width than the row has.
    FlowRow(
        modifier = modifier.fillMaxWidth().focusGroup(),
        horizontalArrangement = Arrangement.spacedBy(buttonSpacing),
        verticalArrangement = Arrangement.spacedBy(buttonSpacing),
    ) {
        TvAudiobookPillButton(
            label = speedLabel,
            icon = Icons.Filled.Speed,
            focusRequester = focusRequester,
            focusSuppressed = focusSuppressed,
            height = buttonHeight,
            onClick = onSpeed,
        )
        TvAudiobookPillButton(
            label = sleepLabel,
            icon = Icons.Filled.Bedtime,
            focusSuppressed = focusSuppressed,
            height = buttonHeight,
            onClick = onSleep,
        )
        if (showChapters) {
            TvAudiobookPillButton(
                label = stringResource(CommonR.string.audiobook_chapters_open),
                icon = Icons.AutoMirrored.Filled.FormatListBulleted,
                focusSuppressed = focusSuppressed,
                height = buttonHeight,
                onClick = onChapters,
            )
        }
        TvAudiobookPillButton(
            label = stringResource(CommonR.string.detail_more),
            icon = Icons.Filled.MoreHoriz,
            focusSuppressed = focusSuppressed,
            height = buttonHeight,
            onClick = onMore,
        )
        TvAudiobookPillButton(
            label = stringResource(CommonR.string.audiobook_player_stop),
            icon = Icons.Filled.Close,
            focusSuppressed = focusSuppressed,
            height = buttonHeight,
            onClick = onStop,
        )
    }
}

/**
 * The book description. Its only action is leaving, but it still needs one:
 * with the covered player suppressed, a panel holding no focusable at all
 * leaves the D-pad dead until Back, and nothing on screen says so.
 */
@Composable
private fun TvAudiobookAboutPanel(
    overview: String,
    onClose: () -> Unit,
    onFocusAcquisitionFailed: () -> Unit,
) {
    val closeFocus = remember { FocusRequester() }
    TvAudiobookOverlayScaffold(
        title = stringResource(CommonR.string.audiobook_about_title),
        initialFocus = closeFocus,
        onAcquisitionFailed = onFocusAcquisitionFailed,
    ) {
        Spacer(Modifier.height(12.dp))
        Text(
            text = overview,
            style = MaterialTheme.typography.bodyLarge,
            color = Color.White.copy(alpha = 0.82f),
            // Generous cap: a description fits the full-height panel; TV
            // can't D-pad-scroll an inner text box.
            maxLines = 30,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(16.dp))
        TvAudiobookOverlayRow(
            label = stringResource(CommonR.string.audiobook_about_close),
            isCurrent = false,
            onSelect = onClose,
            focusRequester = closeFocus,
        )
    }
}

@Composable
private fun TvAudiobookMorePanel(
    skipLabel: String,
    showAbout: Boolean,
    onSkip: () -> Unit,
    onBookmarks: () -> Unit,
    onAbout: () -> Unit,
    onFocusAcquisitionFailed: () -> Unit,
) {
    val firstRowFocus = remember { FocusRequester() }
    TvAudiobookOverlayScaffold(
        title = stringResource(CommonR.string.detail_more),
        initialFocus = firstRowFocus,
        onAcquisitionFailed = onFocusAcquisitionFailed,
    ) {
        Spacer(Modifier.height(12.dp))
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            TvAudiobookMoreRow(
                icon = Icons.Filled.Tune,
                title = stringResource(CommonR.string.audiobook_skipInterval_title),
                subtitle = skipLabel,
                focusRequester = firstRowFocus,
                onClick = onSkip,
            )
            TvAudiobookMoreRow(
                icon = Icons.Filled.Bookmark,
                title = stringResource(CommonR.string.audiobook_bookmarks_title),
                subtitle = stringResource(CommonR.string.audiobook_more_bookmarksSubtitle),
                onClick = onBookmarks,
            )
            if (showAbout) {
                TvAudiobookMoreRow(
                    icon = Icons.Filled.Info,
                    title = stringResource(CommonR.string.audiobook_about_title),
                    subtitle = stringResource(CommonR.string.audiobook_more_aboutSubtitle),
                    onClick = onAbout,
                )
            }
        }
    }
}

@Composable
private fun TvAudiobookMoreRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
    focusRequester: FocusRequester? = null,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    val bg = if (isFocused) Color.White else Color.White.copy(alpha = 0.08f)
    val fg = if (isFocused) Color.Black else Color.White
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(bg)
            .let { mod -> if (focusRequester != null) mod.focusRequester(focusRequester) else mod }
            .focusable(interactionSource = interactionSource)
            .onPreviewKeyEvent { e ->
                if (e.type != KeyEventType.KeyUp) return@onPreviewKeyEvent false
                when (e.key) {
                    Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> {
                        onClick()
                        true
                    }
                    else -> false
                }
            }
            .padding(horizontal = 18.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Icon(imageVector = icon, contentDescription = null, tint = fg, modifier = Modifier.size(24.dp))
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = fg)
            Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = fg.copy(alpha = 0.68f), maxLines = 1)
        }
    }
}

@Composable
private fun TvAudiobookPillButton(
    label: String,
    icon: ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    focusRequester: FocusRequester? = null,
    focusSuppressed: Boolean = false,
    height: Dp = 58.dp,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    val bg = if (isFocused) TvAudiobookControlFocusedFill else TvAudiobookControlFill
    val fg = if (isFocused) Color.Black else Color.White
    Row(
        modifier = modifier
            .height(height)
            .clip(RoundedCornerShape(height / 2))
            .background(bg)
            .let { mod -> if (focusRequester != null) mod.focusRequester(focusRequester) else mod }
            // Ahead of the focusable, so it binds to this pill's own focus target.
            .tvFocusSuppressed(focusSuppressed)
            .focusable(interactionSource = interactionSource)
            .onPreviewKeyEvent { e ->
                if (e.type != KeyEventType.KeyUp) return@onPreviewKeyEvent false
                when (e.key) {
                    Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> { onClick(); true }
                    else -> false
                }
            }
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(imageVector = icon, contentDescription = null, tint = fg, modifier = Modifier.size(18.dp))
        Text(label, style = MaterialTheme.typography.labelLarge, color = fg)
    }
}

@Composable
private fun tvAudiobookCurrentChapterLabel(
    chapters: List<VersionChapter>,
    currentChapterIndex: Int,
    /** Whether the book has two or more chapters. */
    hasChapterLine: Boolean,
): String {
    val chapter = chapters.getOrNull(currentChapterIndex)
    val title = chapter?.title?.trim().orEmpty()
    if (title.isNotBlank()) return title
    if (chapter != null) return stringResource(CommonR.string.options_chapterNumbered, LocaleFormat.integer(chapter.index + 1))
    // The chapter list hasn't caught up with the index yet: "Chapter N" from the index alone.
    if (!hasChapterLine) return ""
    return stringResource(CommonR.string.options_chapterNumbered, LocaleFormat.integer(currentChapterIndex + 1))
}

@Composable
private fun tvAudiobookSpeedLabel(speed: Float): String {
    return stringResource(CommonR.string.audiobook_speed_value, LocaleFormat.decimal(speed.toDouble(), maxFractionDigits = 2))
}

@Composable
private fun tvAudiobookSleepLabel(
    minutesLeft: Int?,
): String = if (minutesLeft != null) {
    pluralStringResource(CommonR.plurals.audiobook_sleepTimer_minutesAbbrev, minutesLeft, minutesLeft)
} else {
    stringResource(CommonR.string.audiobook_sleepTimer_button)
}

@Composable
private fun tvAudiobookSkipLabel(
    skipBackSeconds: Int,
    skipForwardSeconds: Int,
): String {
    return if (skipBackSeconds == skipForwardSeconds) {
        stringResource(CommonR.string.audiobook_skipInterval_summarySame, skipBackSeconds)
    } else {
        stringResource(CommonR.string.audiobook_skipInterval_summaryPair, skipBackSeconds, skipForwardSeconds)
    }
}
