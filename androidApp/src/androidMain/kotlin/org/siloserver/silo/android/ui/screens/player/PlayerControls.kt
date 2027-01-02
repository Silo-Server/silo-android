package org.siloserver.silo.android.ui.screens.player

import android.content.Context
import android.database.ContentObserver
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Brightness6
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PictureInPictureAlt
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.ScreenLockRotation
import androidx.compose.material.icons.rounded.ScreenRotation
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Subtitles
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.semantics.Role
import org.siloserver.silo.android.ui.util.formatClockTime
import org.siloserver.silo.common.i18n.isRightToLeftText
import org.siloserver.silo.common.player.rememberPlayerEndTimeLabel
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.siloserver.silo.android.ui.components.LeftToRight
import org.siloserver.silo.android.ui.components.SeekIntervalIcon
import org.siloserver.silo.common.R as CommonR
import java.util.Locale
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.common.ui.components.RoomsIcon
import org.siloserver.silo.model.catalog.EpisodeLabel

private val PlayButtonSize = 64.dp

// Distances from the bottom of the player. Use the same center for the
// transport and the caption calculation, including its lift in short windows.
internal fun captionReach(timeline: Dp, transportCenter: Dp): Dp {
    val gap = transportCenter - PlayButtonSize / 2 - timeline
    return if (gap < 56.dp) maxOf(timeline, transportCenter + PlayButtonSize / 2) else timeline
}

/**
 * Transport controls over the video, after iOS `MobilePlayerControls`:
 *
 * The times sit over the ends of the seek bar. The three player menus
 * stay on the right below it in every orientation, after the next-episode
 * button when an episode follows.
 *
 * While the seek bar is being scrubbed everything except the bar fades to 12%
 * so the bubble and the picture carry the moment.
 *
 * Tabletop posture groups the same pieces into the lower pane and adds the
 * brightness, volume, and speed shortcuts when they fit. The next-episode
 * button moves there with them.
 */
@Composable
fun PlayerControls(
    title: String,
    subtitle: String,
    isPlaying: Boolean,
    isPaused: Boolean,
    // The loading spinner is up: it takes the play disc's place.
    isLoading: Boolean = false,
    position: Double,
    duration: Double,
    showTotal: Boolean,
    onToggleTime: () -> Unit,
    bufferedPosition: Double,
    audioLabel: String?,
    subtitleLabel: String?,
    subtitlesActive: Boolean,
    chapters: List<org.siloserver.silo.model.catalog.VersionChapter> = emptyList(),
    markers: org.siloserver.silo.domain.player.MarkerTimeline = org.siloserver.silo.domain.player.MarkerTimeline.EMPTY,
    isOrientationLocked: Boolean,
    orientationLockSupported: Boolean = true,
    tabletopMode: Boolean = false,
    playbackSpeed: Double = 1.0,
    // False in a Watch Party, where speed is a session-only 1x.
    playbackSpeedEnabled: Boolean = true,
    nextEpisode: PlayerViewModel.NextEpisodeInfo? = null,
    brightnessFraction: Float = 0.5f,
    // Watch Party guest gate: when false the scrubber + skip buttons are
    // inert and dimmed (seek is host-only, so disabled for all guests).
    // Defaults true for solo playback.
    seekEnabled: Boolean = true,
    // Separate from [seekEnabled]: a guest under guest_play_pause keeps the
    // play/pause affordance but loses seek. Defaults true for solo playback.
    playPauseEnabled: Boolean = true,
    // Resolved video intervals the skip buttons use (profile-wide on a
    // revision-9 server, the legacy fixed pair otherwise).
    skipBackSeconds: Int = PlayerViewModel.LEGACY_VIDEO_SEEK_INTERVALS.backSeconds,
    skipForwardSeconds: Int = PlayerViewModel.LEGACY_VIDEO_SEEK_INTERVALS.forwardSeconds,
    // "MOVIE · 2026" or "SEVERANCE · S2:E4" above the title.
    eyebrow: String = subtitle,
    pictureInPictureAvailable: Boolean = false,
    onEnterPictureInPicture: () -> Unit = {},
    onBack: () -> Unit,
    onPlayPause: () -> Unit,
    onSeek: (Double) -> Unit,
    onSkipForward: () -> Unit,
    onSkipBackward: () -> Unit,
    onToggleOrientationLock: () -> Unit,
    onOpenTracks: (TrackPicker) -> Unit,
    onOpenSettings: () -> Unit,
    onSetPlaybackSpeed: (Double) -> Unit = {},
    onPlayNextEpisode: () -> Unit = {},
    onSetBrightness: (Float) -> Unit = {},
    // True while the seek bar is being dragged, so the auto-hide can hold off.
    onScrubbingChange: (Boolean) -> Unit = {},
    // The server's seek-bar preview for the drag target, and where the drag
    // is (null when it ends). See PlayerProgressBar.
    scrubThumbnail: ImageBitmap? = null,
    onScrubTarget: (Double?) -> Unit = {},
    // Google Cast (Chromecast) button — sits in the top bar alongside the other
    // controls. Provided by PlayerScreen; empty by default so this stateless
    // composable stays test-friendly and decoupled from the Cast SDK. The
    // modifier dresses it as a player disc.
    castSlot: @Composable (Modifier) -> Unit = {},
    /** Opens the rooms picker. Null while no other screen can play this. */
    onOpenRooms: (() -> Unit)? = null,
    // The skip pill clears the timeline. Captions also need to clear Play.
    onBottomReachChanged: (timeline: Dp, captions: Dp) -> Unit = { _, _ -> },
    /** How far down from the top of the window the title row reaches. */
    onTopReachChanged: (Dp) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    var isScrubbing by remember { mutableStateOf(false) }
    val density = LocalDensity.current
    val chromeAlpha by animateFloatAsState(
        targetValue = if (isScrubbing) 0.12f else 1f,
        animationSpec = tween(180),
        label = "playerChromeAlpha",
    )
    // An even dim, as on iOS: the glass is tuned to it, so its glyphs read over any frame.
    val scrim by animateFloatAsState(
        targetValue = if (isScrubbing) 0.55f else 0.40f,
        animationSpec = tween(180),
        label = "playerScrim",
    )

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .drawBehind { drawRect(Color.Black.copy(alpha = scrim)) },
    ) {
        // Header, clocks, seek bar, menus, and the extra utility row in tabletop.
        val rowsHeight = PlayerChrome.TouchSize * (if (tabletopMode) 5 else 4) + PlayButtonSize
        val edgePadding = ((maxHeight - rowsHeight) / 2).coerceIn(0.dp, 12.dp)
        // Leave room for the action row, the bar and the visible time labels.
        val bottomSpace = edgePadding + PlayerChrome.TouchSize * 2 + 20.dp + PlayButtonSize / 2
        val transportCenter = maxOf(maxHeight / 2, bottomSpace)
        // Classify the window before padding and cutouts reduce its height.
        val compactLandscape = isCompactLandscape(maxWidth, maxHeight)
        val contentModifier = if (tabletopMode) {
            Modifier
                .fillMaxSize()
                // The controls pane begins halfway down the window, so a status
                // bar inset here would create a fake gap below the hinge. Only
                // reserve the real bottom navigation/gesture inset.
                .windowInsetsPadding(WindowInsets.navigationBars)
                .padding(horizontal = 20.dp, vertical = minOf(edgePadding, 10.dp))
        } else {
            // Some phones keep reporting the portrait camera inset at
            // the top when the player forces landscape. Respect the actual
            // side insets symmetrically, and only reserve a vertical cutout
            // for portrait windows and large displays.
            val verticalCutout = if (!compactLandscape) {
                Modifier.windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Vertical))
            } else {
                Modifier
            }
            val layoutDirection = LocalLayoutDirection.current
            val safeDrawing = WindowInsets.safeDrawing
            val horizontalInset = with(density) {
                maxOf(
                    safeDrawing.getLeft(this, layoutDirection),
                    safeDrawing.getRight(this, layoutDirection),
                ).toDp()
            }
            Modifier
                .fillMaxSize()
                .padding(horizontal = horizontalInset)
                .then(verticalCutout)
                .padding(horizontal = 18.dp, vertical = edgePadding)
        }

        val topBar: @Composable () -> Unit = {
            PlayerTopBar(
                eyebrow = eyebrow,
                title = title,
                isOrientationLocked = isOrientationLocked,
                orientationLockSupported = orientationLockSupported,
                pictureInPictureAvailable = pictureInPictureAvailable,
                onBack = onBack,
                onEnterPictureInPicture = onEnterPictureInPicture,
                onToggleOrientationLock = onToggleOrientationLock,
                castSlot = castSlot,
                modifier = Modifier
                    .alpha(chromeAlpha)
                    .onGloballyPositioned { coordinates ->
                        onTopReachChanged(with(density) { (coordinates.positionInRoot().y + coordinates.size.height).toDp() })
                    },
            )
        }
        val transport: @Composable () -> Unit = {
            PlayerTransportControls(
                isPlaying = isPlaying,
                isPaused = isPaused,
                isLoading = isLoading,
                seekEnabled = seekEnabled,
                playPauseEnabled = playPauseEnabled,
                skipBackSeconds = skipBackSeconds,
                skipForwardSeconds = skipForwardSeconds,
                onPlayPause = onPlayPause,
                onSkipForward = onSkipForward,
                onSkipBackward = onSkipBackward,
                modifier = Modifier.alpha(chromeAlpha),
            )
        }
        BoxWithConstraints(modifier = contentModifier) {
            val showFullUtilityRow = maxWidth >= 600.dp && maxHeight >= 300.dp
            Column(
                modifier = if (tabletopMode && maxHeight < rowsHeight) {
                    Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                } else {
                    Modifier.fillMaxSize()
                },
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = if (tabletopMode) Arrangement.SpaceBetween else Arrangement.Top,
            ) {
                topBar()
                if (tabletopMode) {
                    transport()
                } else {
                    Spacer(Modifier.weight(1f))
                }
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .padding(horizontal = 4.dp)
                        .onGloballyPositioned { coordinates ->
                            val reach = coordinates.findRootCoordinates().size.height - coordinates.positionInRoot().y
                            val timeline = with(density) { reach.coerceAtLeast(0f).toDp() }
                            onBottomReachChanged(timeline, captionReach(timeline, transportCenter))
                        },
                ) {
                    if (isScrubbing) {
                        // Leave room for the preview without an invisible time button.
                        Spacer(Modifier.height(PlayerChrome.TouchSize))
                    } else {
                        PlayerTimes(
                            position = position,
                            duration = duration,
                            speed = playbackSpeed,
                            showTotal = showTotal,
                            onToggleTime = onToggleTime,
                        )
                    }
                    PlayerProgressBar(
                        position = position,
                        duration = duration,
                        bufferedPosition = bufferedPosition,
                        onSeek = onSeek,
                        enabled = seekEnabled,
                        chapters = chapters,
                        markers = markers,
                        onScrubbingChange = {
                            isScrubbing = it
                            onScrubbingChange(it)
                        },
                        thumbnail = scrubThumbnail,
                        onScrubTarget = onScrubTarget,
                        playbackSpeed = playbackSpeed,
                    )
                    PlayerActionPillRow(
                        audioLabel = audioLabel,
                        subtitleLabel = subtitleLabel,
                        subtitlesActive = subtitlesActive,
                        onOpenTracks = onOpenTracks,
                        onOpenSettings = onOpenSettings,
                        onOpenRooms = onOpenRooms,
                        // The full tabletop utility row has its own.
                        onPlayNextEpisode = onPlayNextEpisode.takeIf {
                            nextEpisode != null && !(tabletopMode && showFullUtilityRow)
                        },
                        modifier = Modifier.alpha(chromeAlpha),
                    )
                }
                if (tabletopMode) {
                    TabletopUtilityRow(
                        playbackSpeed = playbackSpeed,
                        playbackSpeedEnabled = playbackSpeedEnabled,
                        nextEpisode = nextEpisode,
                        compact = !showFullUtilityRow,
                        brightnessFraction = brightnessFraction,
                        onSetPlaybackSpeed = onSetPlaybackSpeed,
                        onPlayNextEpisode = onPlayNextEpisode,
                        onSetBrightness = onSetBrightness,
                    )
                }
            }
        }
        if (!tabletopMode) {
            val y = maxHeight / 2 - transportCenter
            Box(modifier = Modifier.align(Alignment.Center).offset(y = y)) { transport() }
        }
    }
}

/** A phone on its side: the top bar uses the full height there, whatever camera inset is reported. */
internal fun isCompactLandscape(width: Dp, height: Dp): Boolean = width >= height && height < 600.dp

@Composable
private fun PlayerTopBar(
    eyebrow: String,
    title: String,
    isOrientationLocked: Boolean,
    orientationLockSupported: Boolean,
    pictureInPictureAvailable: Boolean,
    onBack: () -> Unit,
    onEnterPictureInPicture: () -> Unit,
    onToggleOrientationLock: () -> Unit,
    castSlot: @Composable (Modifier) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        PlayerIconDisc(
            icon = Icons.Rounded.Close,
            contentDescription = stringResource(CommonR.string.player_menu_close),
            onClick = onBack,
        )
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(start = 8.dp),
        ) {
            if (eyebrow.isNotBlank()) {
                Text(
                    text = eyebrow.uppercase(),
                    style = PlayerType.Eyebrow,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = title,
                style = PlayerType.HudTitle,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 1.dp),
            )
        }
        if (orientationLockSupported) {
            PlayerIconDisc(
                icon = if (isOrientationLocked) Icons.Rounded.ScreenLockRotation else Icons.Rounded.ScreenRotation,
                contentDescription = stringResource(
                    if (isOrientationLocked) CommonR.string.player_orientation_unlock else CommonR.string.player_orientation_lock,
                ),
                active = isOrientationLocked,
                onClick = onToggleOrientationLock,
            )
        }
        if (pictureInPictureAvailable) {
            PlayerIconDisc(
                icon = Icons.Rounded.PictureInPictureAlt,
                contentDescription = stringResource(CommonR.string.player_controls_pictureInPicture),
                onClick = onEnterPictureInPicture,
            )
        }
        castSlot(Modifier.playerDiscSurface())
    }
}

/** Dresses a foreign button (Cast) as a player disc. */
private fun Modifier.playerDiscSurface(): Modifier = this
    .minimumInteractiveComponentSize()
    .size(PlayerChrome.DiscSize)
    .playerGlass(CircleShape)

@Composable
private fun PlayerTransportControls(
    isPlaying: Boolean,
    isPaused: Boolean,
    isLoading: Boolean,
    seekEnabled: Boolean,
    playPauseEnabled: Boolean,
    skipBackSeconds: Int,
    skipForwardSeconds: Int,
    onPlayPause: () -> Unit,
    onSkipForward: () -> Unit,
    onSkipBackward: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val showPlay = isPaused || !isPlaying
    // Transport stays left to right in every language: back on the left, as
    // on the seek bar.
    LeftToRight {
        Row(
            modifier = modifier,
            horizontalArrangement = Arrangement.spacedBy(48.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            PlayerDisc(
                contentDescription = pluralStringResource(CommonR.plurals.player_controls_skipBack, skipBackSeconds, skipBackSeconds),
                onClick = onSkipBackward,
                size = 52.dp,
                enabled = seekEnabled,
            ) {
                SeekIntervalIcon(
                    forward = false,
                    seconds = skipBackSeconds,
                    contentDescription = null,
                    tint = PlayerChrome.Paper,
                    modifier = Modifier.size(31.dp),
                )
            }
            // While loading, the spinner stands where the disc was; the slot still
            // plays or pauses, so a stall never takes the control away.
            PlayerDisc(
                contentDescription = stringResource(if (showPlay) CommonR.string.player_controls_play else CommonR.string.player_controls_pause),
                onClick = onPlayPause,
                size = PlayButtonSize,
                enabled = playPauseEnabled,
                fill = if (isLoading) Color.Transparent else PlayerChrome.Paper,
                contentColor = PlayerChrome.Ink,
                stateDescription = stringResource(CommonR.string.common_loading).takeIf { isLoading },
            ) {
                if (isLoading) {
                    PlayerLoadingSpinner()
                } else {
                    Icon(
                        imageVector = if (showPlay) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
                        contentDescription = null,
                        tint = PlayerChrome.Ink,
                        // The play triangle's visual centre sits left of its box.
                        modifier = Modifier
                            .size(36.dp)
                            .offset(x = if (showPlay) 2.dp else 0.dp),
                    )
                }
            }
            PlayerDisc(
                contentDescription = pluralStringResource(CommonR.plurals.player_controls_skipForward, skipForwardSeconds, skipForwardSeconds),
                onClick = onSkipForward,
                size = 52.dp,
                enabled = seekEnabled,
            ) {
                SeekIntervalIcon(
                    forward = true,
                    seconds = skipForwardSeconds,
                    contentDescription = null,
                    tint = PlayerChrome.Paper,
                    modifier = Modifier.size(31.dp),
                )
            }
        }
    }
}

@Composable
private fun PlayerTimes(
    position: Double,
    duration: Double,
    speed: Double,
    showTotal: Boolean,
    onToggleTime: () -> Unit,
) {
    val known = duration.isFinite() && duration > 0
    val elapsed = formatClockTime(if (known) position.coerceIn(0.0, duration) else position)
    val right = if (showTotal && known) formatClockTime(duration) else remainingTimeLabel(position, duration)
    val end = rememberPlayerEndTimeLabel(if (known) duration - position else 0.0, speed)
    // Keep the minus sign beside its digits when the clock label is RTL.
    val time = if (isRightToLeftText()) "\u2066$right\u2069" else right
    val measure = rememberTextMeasurer()
    LeftToRight {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.Bottom,
        ) {
            Text(text = elapsed, style = PlayerType.Time, maxLines = 1)
            BoxWithConstraints(modifier = Modifier.weight(1f), contentAlignment = Alignment.BottomEnd) {
                val full = listOfNotNull(time, end).joinToString(" · ")
                val fits = measure.measure(full, PlayerType.Time, softWrap = false).size.width <= constraints.maxWidth
                Box(
                    modifier = Modifier
                        .height(PlayerChrome.TouchSize)
                        .widthIn(min = PlayerChrome.TouchSize)
                        .clickable(
                            role = Role.Button,
                            onClickLabel = stringResource(CommonR.string.player_progress_toggleTime),
                            onClick = onToggleTime,
                        ),
                    contentAlignment = Alignment.BottomEnd,
                ) {
                    Text(
                        text = if (fits) full else time,
                        style = PlayerType.Time,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun PlayerActionPillRow(
    audioLabel: String?,
    subtitleLabel: String?,
    subtitlesActive: Boolean,
    onOpenTracks: (TrackPicker) -> Unit,
    onOpenSettings: () -> Unit,
    onOpenRooms: (() -> Unit)?,
    onPlayNextEpisode: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val next = stringResource(CommonR.string.cast_remote_nextEpisode)
    val rooms = stringResource(CommonR.string.remote_devices_title)
    val audio = stringResource(CommonR.string.player_tracks_audio)
    val subtitles = stringResource(CommonR.string.player_tracks_subtitles)
    val playback = stringResource(CommonR.string.player_hud_playback)
    val labels = listOfNotNull(
        rooms.takeIf { onOpenRooms != null },
        audio.takeIf { audioLabel != null },
        subtitles.takeIf { subtitleLabel != null },
        playback,
    )
    val measure = rememberTextMeasurer()
    val density = LocalDensity.current
    LeftToRight {
        BoxWithConstraints(modifier = modifier.fillMaxWidth()) {
            val gap = 8.dp
            fun textWidth(label: String): Dp {
                val px = measure.measure(label, PlayerType.PillLabel, softWrap = false).size.width
                return with(density) { px.toDp() } + 28.dp
            }
            val widths = labels.map(::textWidth)
            val textOnly = widths.fold(0.dp) { sum, width -> sum + maxOf(width, PlayerChrome.TouchSize) }
            val full = textOnly + 28.dp * labels.size
            val nextSpace = if (onPlayNextEpisode != null) PlayerChrome.TouchSize + gap else 0.dp
            val available = maxWidth - gap * (labels.size - 1) - nextSpace
            // Play on is known by its icon, so names without icons are no option beside it.
            val showLabels = (if (onOpenRooms == null) textOnly else full) <= available
            val showIcons = !showLabels || full <= available
            // Play on keeps its name when the others have only their icons, as on iOS.
            val showRoomsLabel = showLabels ||
                onOpenRooms != null && widths.first() + 28.dp + PlayerChrome.TouchSize * (labels.size - 1) <= available
            // The next-episode button is known by its icon, so it gives up its
            // name before the menus lose anything.
            val showNextLabel = onPlayNextEpisode != null &&
                full + textWidth(next) + 28.dp - PlayerChrome.TouchSize <= available
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(gap, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // Down here, away from skip forward, so a missed tap on that
                // doesn't leave the episode.
                if (onPlayNextEpisode != null) {
                    PlayerActionPill(
                        icon = Icons.Rounded.SkipNext,
                        label = next,
                        onClick = onPlayNextEpisode,
                        showLabel = showNextLabel,
                    )
                }
                if (onOpenRooms != null) {
                    PlayerActionPill(
                        icon = RoomsIcon,
                        label = rooms,
                        onClick = onOpenRooms,
                        showIcon = showIcons,
                        showLabel = showRoomsLabel,
                    )
                }
                if (audioLabel != null) {
                    PlayerActionPill(
                        icon = Icons.AutoMirrored.Rounded.VolumeUp,
                        label = audio,
                        stateDescription = audioLabel,
                        onClick = { onOpenTracks(TrackPicker.Audio) },
                        showIcon = showIcons,
                        showLabel = showLabels,
                    )
                }
                if (subtitleLabel != null) {
                    PlayerActionPill(
                        icon = Icons.Rounded.Subtitles,
                        label = subtitles,
                        stateDescription = subtitleLabel,
                        onClick = { onOpenTracks(TrackPicker.Subtitles) },
                        showIcon = showIcons,
                        showLabel = showLabels,
                        active = subtitlesActive,
                    )
                }
                PlayerActionPill(
                    icon = Icons.Rounded.Tune,
                    label = playback,
                    onClick = onOpenSettings,
                    showIcon = showIcons,
                    showLabel = showLabels,
                )
            }
        }
    }
}

@Composable
private fun TabletopUtilityRow(
    playbackSpeed: Double,
    playbackSpeedEnabled: Boolean,
    nextEpisode: PlayerViewModel.NextEpisodeInfo?,
    compact: Boolean,
    brightnessFraction: Float,
    onSetPlaybackSpeed: (Double) -> Unit,
    onPlayNextEpisode: () -> Unit,
    onSetBrightness: (Float) -> Unit,
) {
    val context = LocalContext.current

    val brightnessControl: @Composable (Modifier) -> Unit = { modifier ->
        TabletopSliderControl(
            icon = Icons.Rounded.Brightness6,
            contentDescription = stringResource(CommonR.string.player_controls_brightness),
            value = brightnessFraction,
            onValueChange = onSetBrightness,
            modifier = modifier,
        )
    }

    if (compact) {
        brightnessControl(Modifier.fillMaxWidth())
        return
    }

    val audioManager = remember {
        context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    }
    val maxVolume = remember(audioManager) {
        audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
    }
    var volumeFraction by remember(audioManager, maxVolume) {
        mutableFloatStateOf(
            audioManager.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / maxVolume,
        )
    }
    val contentResolver = context.contentResolver
    DisposableEffect(audioManager, maxVolume, contentResolver) {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                volumeFraction =
                    audioManager.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / maxVolume
            }
        }
        contentResolver.registerContentObserver(Settings.System.CONTENT_URI, true, observer)
        onDispose { contentResolver.unregisterContentObserver(observer) }
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TabletopSliderControl(
            icon = Icons.AutoMirrored.Rounded.VolumeUp,
            contentDescription = stringResource(CommonR.string.player_controls_volume),
            value = volumeFraction,
            onValueChange = { fraction ->
                volumeFraction = fraction
                audioManager.setStreamVolume(
                    AudioManager.STREAM_MUSIC,
                    (fraction * maxVolume).toInt().coerceIn(0, maxVolume),
                    0,
                )
            },
            modifier = Modifier.weight(1f),
        )
        brightnessControl(Modifier.weight(1f))
        if (playbackSpeedEnabled) {
            TabletopActionButton(
                icon = Icons.Rounded.Speed,
                label = playbackSpeedLabel(playbackSpeed),
                onClick = { onSetPlaybackSpeed(nextTabletopPlaybackSpeed(playbackSpeed)) },
            )
        }
        nextEpisode?.let { episode ->
            TabletopActionButton(
                icon = Icons.Rounded.SkipNext,
                // A date-labeled series (sports) names the game by its air date.
                // A `%d` code read without arguments: resources would print the app's digits (D75), codes stay ASCII (D78).
                label = EpisodeLabel.airDate(episode.episodeLabels, episode.airDate)
                    ?.let { stringResource(CommonR.string.cast_remote_nextNamed, it.text()) }
                    ?: stringResource(CommonR.string.player_controls_nextEpisode).format(Locale.ROOT, episode.seasonNumber, episode.episodeNumber),
                onClick = onPlayNextEpisode,
            )
        }
    }
}

@Composable
private fun TabletopSliderControl(
    icon: ImageVector,
    contentDescription: String,
    value: Float,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .height(48.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(PlayerChrome.Raised)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = PlayerChrome.Paper.copy(alpha = 0.82f),
            modifier = Modifier.size(20.dp),
        )
        Slider(
            value = value,
            onValueChange = onValueChange,
            colors = SliderDefaults.colors(
                thumbColor = PlayerChrome.Paper,
                activeTrackColor = PlayerChrome.Paper,
                inactiveTrackColor = Color.White.copy(alpha = 0.22f),
            ),
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun TabletopActionButton(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .height(48.dp)
            .widthIn(min = 112.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(PlayerChrome.Raised)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = PlayerChrome.Paper,
            modifier = Modifier.size(19.dp),
        )
        Text(text = label, style = PlayerType.PillLabel, maxLines = 1)
    }
}

internal fun nextTabletopPlaybackSpeed(current: Double): Double =
    listOf(1.0, 1.25, 1.5, 2.0).firstOrNull { it > current + 0.001 } ?: 1.0

@Composable
internal fun playbackSpeedLabel(speed: Double): String =
    stringResource(CommonR.string.player_controls_speedButton, formatPlaybackSpeed(speed))
