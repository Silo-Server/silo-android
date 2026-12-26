package org.siloserver.silo.android.ui.screens.audiobook

import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ViewSidebar
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.SpeakerGroup
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import androidx.mediarouter.app.SystemOutputSwitcherDialogController
import androidx.window.layout.FoldingFeature
import org.siloserver.silo.audiobook.AudiobookChapters
import org.siloserver.silo.common.audiobook.AudioPlayerBackground
import org.siloserver.silo.common.audiobook.AudiobookText
import org.siloserver.silo.common.audiobook.rememberAudioCoverPalette
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.player.AudiobookPlayerUiState
import org.siloserver.silo.common.player.AudiobookPlayerViewModel
import org.siloserver.silo.common.ui.components.ThumbhashImage
import org.siloserver.silo.android.ui.components.ErrorView
import org.siloserver.silo.android.ui.screens.player.rememberFoldBounds
import org.siloserver.silo.android.ui.theme.SiloBackground
import org.siloserver.silo.common.player.errorText
import org.siloserver.silo.common.player.skipIntervalErrorText

/**
 * Dedicated audiobook player UI: the cover, title, timeline, transport and
 * chips, arranged for the window's size by [audiobookPlayerLayout].
 *
 * The screen only shows [viewModel]'s session. Playback runs in the app-wide
 * [AudiobookPlaybackBridge], so [onMinimize] (the chevron, or Back) leaves the
 * book playing under the mini player; [onStop] ends the session.
 */
@Composable
fun AudiobookPlayerScreen(
    viewModel: AudiobookPlayerViewModel,
    onMinimize: () -> Unit,
    onStop: () -> Unit,
) {
    val state by viewModel.uiState.collectAsState()
    val currentChapterIndex by viewModel.currentChapterIndex.collectAsState()
    val hasNextChapter by viewModel.hasNextChapter.collectAsState()

    // Apple's AudioCoverPalette: the cover's quadrant colors tint the
    // backdrop and its most vivid one becomes the controls' accent.
    val palette = rememberAudioCoverPalette(state.coverUrl, fallbackAccent = MaterialTheme.colorScheme.primary)
    val accent = palette.accent
    val isPlaying = !state.isPaused && state.streamUrl != null
    val chapterTitle = state.chapters.getOrNull(currentChapterIndex)
        ?.let { currentChapterIndex to it }
        ?.let { (index, chapter) ->
            chapter.title.takeIf { it.isNotBlank() }
                ?: stringResource(CommonR.string.detail_audiobook_chapter, LocaleFormat.integer(index + 1))
        }

    if (state.offerSwitchToAutomatic) {
        AlertDialog(
            onDismissRequest = onMinimize,
            text = { Text(state.errorText().orEmpty()) },
            confirmButton = {
                TextButton(onClick = viewModel::switchToAutomatic) {
                    Text(stringResource(CommonR.string.player_error_switchToAutomatic))
                }
            },
            dismissButton = {
                TextButton(onClick = onStop) {
                    Text(stringResource(CommonR.string.audiobook_player_stop))
                }
            },
        )
    }

    Box(modifier = Modifier.fillMaxSize()) {
        // The player stays on black like the video player; the cover mesh
        // drifts over it while the book plays.
        AudioPlayerBackground(
            palette = palette,
            isPlaying = isPlaying,
            baseColor = SiloBackground,
            modifier = Modifier.fillMaxSize(),
        )
        val error = state.errorText().takeUnless { state.offerSwitchToAutomatic }
        if (error != null && state.streamUrl == null) {
            // Nothing is left to control, so the reason and a way on replace the player.
            AudiobookErrorPage(state, error, viewModel::retryPlayback, onMinimize = onMinimize, onStop = onStop)
            return@Box
        }
        BoxWithConstraints(Modifier.fillMaxSize()) {
            // From the window, not the device, so split screen and resizing count too.
            val bookFold = rememberFoldBounds(LocalActivity.current) {
                it.state == FoldingFeature.State.HALF_OPENED && it.orientation == FoldingFeature.Orientation.VERTICAL
            }
            val layout = audiobookPlayerLayout(maxWidth.value, maxHeight.value, heldLikeABook = bookFold != null)
            // Kept apart, so turning a tablet doesn't open or close the other's.
            var stageTab by rememberSaveable { mutableStateOf<AudiobookInspectorTab?>(null) }
            var splitTab by rememberSaveable { mutableStateOf<AudiobookInspectorTab?>(AudiobookInspectorTab.Chapters) }
            var sheet by rememberSaveable { mutableStateOf<AudiobookInspectorTab?>(null) }
            var showBookmarksSheet by remember { mutableStateOf(false) }
            var showSkipSheet by remember { mutableStateOf(false) }
            val open: (AudiobookInspectorTab) -> Unit = { tab ->
                when (layout) {
                    AudiobookPlayerLayout.Stage -> stageTab = tab
                    AudiobookPlayerLayout.Split -> splitTab = tab
                    else -> sheet = tab
                }
            }
            val inspectorTab = when (layout) {
                AudiobookPlayerLayout.Stage -> stageTab
                AudiobookPlayerLayout.Split -> splitTab
                else -> null
            }
            // There it covers the controls, where a failure shows its reason.
            LaunchedEffect(error) { if (error != null) stageTab = null }
            // A book still loading doesn't know its chapters yet.
            val tabs = AudiobookInspectorTab.entries.filter {
                it != AudiobookInspectorTab.Chapters || state.chapters.isNotEmpty() || state.isLoading
            }
            val chapterLine = chapterTitle?.let {
                AudiobookText.chapterLine(LocalResources.current, it, state.chapterTimeLeftSeconds)
            }
            val sleepChoice by viewModel.sleepTimerChoice.collectAsState()
            BackHandler(enabled = layout == AudiobookPlayerLayout.Stage && inspectorTab != null) { stageTab = null }

            val parts = AudiobookPlayerParts(
                topBar = {
                    // Top bar mirrors iOS: chevron-down to minimize (left), 48dp hit
                    // targets (Android minimum), secondary tint, and the bookmark and
                    // stop actions on the trailing side.
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IconButton(
                            onClick = onMinimize,
                            modifier = Modifier.size(48.dp),
                        ) {
                            Icon(
                                Icons.Filled.KeyboardArrowDown,
                                contentDescription = stringResource(CommonR.string.audiobook_player_minimize),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(modifier = Modifier.weight(1f))
                        // Android's counterpart to Apple's AirPlay button. The system
                        // has no output switcher to open before Android 11.
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            val context = LocalContext.current
                            IconButton(
                                onClick = { SystemOutputSwitcherDialogController.showDialog(context) },
                                modifier = Modifier.size(48.dp),
                            ) {
                                Icon(
                                    Icons.Outlined.SpeakerGroup,
                                    contentDescription = stringResource(CommonR.string.audiobook_player_audioOutput),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        IconButton(
                            onClick = { showBookmarksSheet = true },
                            modifier = Modifier.size(48.dp),
                        ) {
                            Icon(
                                Icons.Filled.Bookmark,
                                contentDescription = stringResource(CommonR.string.audiobook_bookmarks_open),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (layout == AudiobookPlayerLayout.Split) {
                            IconToggleButton(
                                checked = splitTab != null,
                                onCheckedChange = { splitTab = if (it) tabs.first() else null },
                                modifier = Modifier.size(48.dp),
                            ) {
                                Icon(
                                    Icons.AutoMirrored.Outlined.ViewSidebar,
                                    contentDescription = stringResource(
                                        if (AudiobookInspectorTab.Chapters in tabs) {
                                            CommonR.string.options_chapters
                                        } else {
                                            CommonR.string.audiobook_sleepTimer_button
                                        },
                                    ),
                                    tint = if (splitTab != null) accent else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        StopButton(onStop)
                    }
                },
                cover = { size ->
                    AudiobookCover(state.title, state.coverUrl, state.coverThumbhash, isPlaying, size)
                },
                title = { align ->
                    AudiobookTitleBlock(
                        title = state.title.ifBlank { stringResource(CommonR.string.audiobook_player_loading) },
                        author = state.author,
                        chapterTitle = chapterLine,
                        accent = accent,
                        textAlign = align,
                    )
                },
                controls = {
                    if (state.isStarting) {
                        val loading = stringResource(CommonR.string.audiobook_player_loading)
                        Box(
                            // As tall as the controls, so the page doesn't jump when they come.
                            modifier = Modifier.fillMaxWidth().height(158.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            CircularProgressIndicator(
                                color = accent,
                                modifier = Modifier.semantics { contentDescription = loading },
                            )
                        }
                    } else {
                        Column {
                            // Playback goes on, so this doesn't take over the page.
                            error?.let {
                                Text(
                                    text = it,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.error,
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier.fillMaxWidth().padding(bottom = 16.dp),
                                )
                            }
                            ChapterProgressBar(
                                chapters = state.chapters,
                                positionSeconds = state.positionSeconds,
                                durationSeconds = state.durationSeconds,
                                playbackSpeed = state.playbackSpeed,
                                accent = accent,
                                skipBackSeconds = state.skipBackSeconds,
                                skipForwardSeconds = state.skipForwardSeconds,
                                onSeek = { viewModel.seekTo(it) },
                                modifier = Modifier.padding(horizontal = 8.dp),
                            )
                            Spacer(modifier = Modifier.height(if (layout == AudiobookPlayerLayout.Short) 8.dp else 20.dp))
                            AudiobookTransport(
                                // Drive the icon from pause intent so it stays "pause" through the
                                // transient rebuffer a seek causes (isPlaying briefly flips false).
                                isPlaying = !state.isPaused,
                                // After a failure Play stays live: it starts playback again.
                                enabled = state.streamUrl != null || state.canRetryPlayback,
                                hasChapters = state.chapters.isNotEmpty(),
                                hasNextChapter = hasNextChapter,
                                skipBackSeconds = state.skipBackSeconds,
                                skipForwardSeconds = state.skipForwardSeconds,
                                onPrevChapter = { viewModel.skipToPreviousChapter() },
                                onSkipBack = { viewModel.skipBack() },
                                onTogglePlay = { viewModel.togglePlay() },
                                onSkipForward = { viewModel.skipForward() },
                                onNextChapter = { viewModel.skipToNextChapter() },
                                accent = accent,
                            )
                        }
                    }
                },
                chips = {
                    if (state.isStarting) {
                        Spacer(Modifier.height(36.dp)) // The chips' height, for the same reason.
                    } else {
                        AudiobookSecondaryBar(
                            speedLabel = stringResource(CommonR.string.audiobook_speed_value, formatSpeed(state.playbackSpeed)),
                            sleepLabel = state.sleepTimerMinutesLeft
                                ?.let { pluralStringResource(CommonR.plurals.audiobook_sleepTimer_minutesShort, it, it) }
                                ?: stringResource(CommonR.string.audiobook_sleepTimer_button),
                            skipLabel = stringResource(CommonR.string.audiobook_skip_secondsShort, state.skipBackSeconds),
                            onSpeedClick = { open(AudiobookInspectorTab.Speed) },
                            onSleepClick = { open(AudiobookInspectorTab.Sleep) },
                            onSkipClick = { showSkipSheet = true },
                            onChaptersClick = { open(AudiobookInspectorTab.Chapters) },
                            // Beside the open inspector, its own tab already leads there.
                            showChapters = state.chapters.isNotEmpty() && inspectorTab == null,
                            speedActive = state.playbackSpeed != 1.0f,
                            sleepActive = state.sleepTimerMinutesLeft != null,
                            accent = accent,
                        )
                    }
                },
                about = { AboutBook(state.overview) },
                inspector = { modifier ->
                    AudiobookInspector(
                        tabs = tabs,
                        selected = inspectorTab?.takeIf { it in tabs } ?: tabs.first(),
                        onSelect = open,
                        bookSecondsLeft = AudiobookChapters.listeningTime(
                            state.durationSeconds - state.positionSeconds,
                            state.playbackSpeed,
                        ),
                        modifier = modifier,
                    ) { tab ->
                        when (tab) {
                            AudiobookInspectorTab.Chapters -> ChapterList(
                                chapters = state.chapters,
                                currentChapterIndex = currentChapterIndex,
                                onJumpTo = viewModel::jumpToChapter,
                                accent = accent,
                                modifier = Modifier.fillMaxSize().padding(horizontal = 20.dp),
                                follow = true,
                            )
                            AudiobookInspectorTab.Sleep -> InspectorChoices {
                                SleepTimerChoices(
                                    currentChoice = sleepChoice,
                                    minutesLeft = state.sleepTimerMinutesLeft,
                                    chapterSecondsLeft = state.chapterTimeLeftSeconds,
                                    onChoiceSelected = viewModel::applySleepTimer,
                                )
                            }
                            AudiobookInspectorTab.Speed -> InspectorChoices {
                                SpeedChoices(state.playbackSpeed, viewModel::setSpeed, viewModel::setDefaultSpeed)
                            }
                        }
                    }
                },
                inspectorHeader = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        AudiobookCover(state.title, state.coverUrl, state.coverThumbhash, isPlaying = true, Modifier.size(48.dp))
                        AudiobookTitleBlock(
                            title = state.title,
                            author = null,
                            chapterTitle = chapterLine,
                            accent = accent,
                            textAlign = TextAlign.Start,
                            modifier = Modifier.weight(1f),
                        )
                        IconButton(
                            onClick = { viewModel.togglePlay() },
                            enabled = state.streamUrl != null || state.canRetryPlayback,
                        ) {
                            Icon(
                                if (state.isPaused) Icons.Filled.PlayArrow else Icons.Filled.Pause,
                                contentDescription = stringResource(
                                    if (state.isPaused) CommonR.string.player_audio_play else CommonR.string.player_audio_pause,
                                ),
                                tint = accent,
                            )
                        }
                        IconButton(onClick = { stageTab = null }) {
                            Icon(
                                Icons.Filled.KeyboardArrowDown,
                                contentDescription = stringResource(CommonR.string.common_done),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                },
            )

            // The background runs under the system bars and a camera cutout; the
            // controls stay clear of them so the minimize and stop buttons take taps.
            Box(Modifier.fillMaxSize().safeDrawingPadding()) {
                when (layout) {
                    AudiobookPlayerLayout.Portrait -> PortraitAudiobookPlayer(parts)
                    AudiobookPlayerLayout.Short -> ShortAudiobookPlayer(parts)
                    AudiobookPlayerLayout.Stage -> StageAudiobookPlayer(parts, inspectorOpen = inspectorTab != null)
                    AudiobookPlayerLayout.Split -> SplitAudiobookPlayer(
                        parts,
                        inspectorOpen = inspectorTab != null,
                        hingeWidth = bookFold?.let { with(LocalDensity.current) { it.width().toDp() } },
                    )
                }
            }

            if (showBookmarksSheet) {
                val bookmarks by viewModel.bookmarks.collectAsState()
                AudiobookBookmarksSheet(
                    bookmarks = bookmarks,
                    onJumpTo = { viewModel.jumpToBookmark(it); showBookmarksSheet = false },
                    onDelete = { viewModel.removeBookmark(it.id) },
                    onAddCurrent = { viewModel.addBookmark() },
                    onDismiss = { showBookmarksSheet = false },
                )
            }
            if (showSkipSheet) {
                AudiobookSkipIntervalSheet(
                    skipBackSeconds = state.skipBackSeconds,
                    skipForwardSeconds = state.skipForwardSeconds,
                    onSkipBackSelected = viewModel::setSkipBackSeconds,
                    onSkipForwardSelected = viewModel::setSkipForwardSeconds,
                    onDismiss = {
                        showSkipSheet = false
                        viewModel.clearSkipIntervalError()
                    },
                    choices = state.skipIntervalChoices,
                    profileWide = state.skipIntervalsProfileWide,
                    editable = state.skipIntervalsEditable,
                    errorMessage = state.skipIntervalErrorText(),
                )
            }
            when (sheet) {
                AudiobookInspectorTab.Speed -> AudiobookSpeedSheet(
                    currentSpeed = state.playbackSpeed,
                    onSpeedChanged = viewModel::setSpeed,
                    onSetDefault = viewModel::setDefaultSpeed,
                    onDismiss = { sheet = null },
                )
                AudiobookInspectorTab.Sleep -> AudiobookSleepTimerSheet(
                    currentChoice = sleepChoice,
                    minutesLeft = state.sleepTimerMinutesLeft,
                    chapterSecondsLeft = state.chapterTimeLeftSeconds,
                    onChoiceSelected = viewModel::applySleepTimer,
                    onDismiss = { sheet = null },
                )
                AudiobookInspectorTab.Chapters -> ChaptersSheet(
                    chapters = state.chapters,
                    currentChapterIndex = currentChapterIndex,
                    onJumpTo = { viewModel.jumpToChapter(it) },
                    onDismiss = { sheet = null },
                    accent = accent,
                )
                null -> Unit
            }
        }
    }
}

/**
 * Why the book can't play. Back keeps the book in the mini player only if its
 * Play can start it again, and then Stop is here too: while the failure lasts,
 * nothing else could close the book.
 */
@Composable
private fun AudiobookErrorPage(
    state: AudiobookPlayerUiState,
    message: String,
    onRetry: () -> Unit,
    onMinimize: () -> Unit,
    onStop: () -> Unit,
) {
    val backMinimizes = state.canRetryPlayback && state.selectedFileId != null
    val onBack = if (backMinimizes) onMinimize else onStop
    BackHandler(onBack = onBack)
    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        if (backMinimizes) {
            StopButton(onStop, Modifier.align(Alignment.End).padding(top = 8.dp, end = 24.dp))
        }
        // Scrolls when a short window or large text leaves the buttons no room.
        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
            ErrorView(
                message = message,
                onRetry = if (state.canRetryPlayback) onRetry else null,
                onBack = onBack,
                modifier = Modifier.verticalScroll(rememberScrollState()).heightIn(min = maxHeight),
            )
        }
    }
}

/** Ends the session; the chevron only minimizes (iOS xmark). */
@Composable
private fun StopButton(onStop: () -> Unit, modifier: Modifier = Modifier) {
    IconButton(
        onClick = onStop,
        modifier = modifier.size(48.dp),
    ) {
        Icon(
            Icons.Filled.Close,
            contentDescription = stringResource(CommonR.string.audiobook_player_stop),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * The book's description. Shown in the player itself so it's available
 * offline too, where there's no detail screen to read it from.
 */
@Composable
private fun AboutBook(overview: String?) {
    if (overview.isNullOrBlank()) return
    Column(Modifier.fillMaxWidth()) {
        Spacer(modifier = Modifier.height(28.dp))
        Text(
            text = stringResource(CommonR.string.audiobook_about_title),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = overview,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
