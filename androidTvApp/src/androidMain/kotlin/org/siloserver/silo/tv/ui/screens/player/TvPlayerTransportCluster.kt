package org.siloserver.silo.tv.ui.screens.player

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.List
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.Subtitles
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.onClick as onAccessibilityClick
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import org.siloserver.silo.common.R as CommonR

/**
 * One focus requester per transport control, kept by the overlay so a closing
 * menu can hand focus back to the button that opened it.
 */
@Stable
internal class TvTransportFocus {
    private val requesters = mutableMapOf<TvTransportTarget, FocusRequester>()

    fun requester(target: TvTransportTarget): FocusRequester = requesters.getOrPut(target) { FocusRequester() }

    /**
     * The press that moved focus here from the timeline or a row. Buttons act
     * on release, and this one is spent. It is named rather than the presses a
     * button saw go down: one can start before focus has settled.
     */
    var arrivedBy = -1L
}

/**
 * The buttons under the timeline, mirroring
 * `iosApp/.../tvOS/TVPlayerTransportCluster.swift`: Pause, the menus, then Next
 * episode, each with its name. Left and Right skip and Back closes, so nothing
 * here does. Focus inverts a button to white with a black glyph, never a scale.
 * While a menu is open the row stays on screen out of the focus graph, and the
 * open menu's button keeps a light wash.
 */
@Composable
internal fun TvPlayerTransportCluster(
    isPlaying: Boolean,
    onPlayPause: () -> Unit,
    menus: List<TvPlayerMenu>,
    /** The menu open above the row, or null. */
    openMenu: TvPlayerMenu?,
    onOpenMenu: (TvPlayerMenu) -> Unit,
    /** Non-null only when there is a next title to show. */
    onNextEpisode: (() -> Unit)?,
    enabled: Boolean,
    focus: TvTransportFocus,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    /** Reports each control as it takes focus. */
    onFocusedTarget: (TvTransportTarget) -> Unit,
    /** Where a menu's button starts, for the menu to stand above it. */
    onMenuPlaced: (TvPlayerMenu, Int) -> Unit,
    modifier: Modifier = Modifier,
    /** "Return to E1" after a pick from a row, while it is offered. */
    titleReturnLabel: String? = null,
    onReturnToTitle: () -> Unit = {},
    /** Non-null on channels: the channel list. */
    onChannels: (() -> Unit)? = null,
    /** In place of "Subtitles", where the button turns the only ones on and off. */
    subtitlesLabel: String? = null,
    /** A shuffle of films has no next episode to name, only another pick. */
    picksAnother: Boolean = false,
    /** A channel on its way has nothing to pause yet. The button keeps its focus. */
    dimsPlayPause: Boolean = false,
) {
    Row(
        modifier = modifier.height(TvPlayerMetrics.ButtonHeight),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        TvPlayerButton(
            label = stringResource(if (isPlaying) CommonR.string.player_controls_pause else CommonR.string.player_controls_play),
            icon = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
            target = TvTransportTarget.PlayPause,
            focus = focus,
            enabled = enabled,
            onClick = onPlayPause,
            onMoveUp = onMoveUp,
            onMoveDown = onMoveDown,
            onFocusedTarget = onFocusedTarget,
            modifier = if (dimsPlayPause) Modifier.alpha(0.5f) else Modifier,
        )
        if (onChannels != null) {
            TvPlayerButton(
                label = stringResource(CommonR.string.tv_player_channels),
                icon = Icons.AutoMirrored.Rounded.List,
                target = TvTransportTarget.Channels,
                focus = focus,
                enabled = enabled,
                onClick = onChannels,
                onMoveUp = onMoveUp,
                onMoveDown = onMoveDown,
                onFocusedTarget = onFocusedTarget,
            )
        }
        if (titleReturnLabel != null) {
            key(TvTransportTarget.ReturnToTitle) {
                TvPlayerButton(
                    label = titleReturnLabel,
                    icon = Icons.AutoMirrored.Rounded.Undo,
                    target = TvTransportTarget.ReturnToTitle,
                    focus = focus,
                    enabled = enabled,
                    onClick = onReturnToTitle,
                    onMoveUp = onMoveUp,
                    onMoveDown = onMoveDown,
                    onFocusedTarget = onFocusedTarget,
                )
            }
        }
        menus.forEach { menu ->
            // Keyed, so a button that appears ahead of the focused one
            // does not take over its slot and its focus.
            key(menu) {
                TvPlayerButton(
                    label = subtitlesLabel?.takeIf { menu == TvPlayerMenu.Subtitles } ?: stringResource(menu.labelRes),
                    icon = menu.icon,
                    target = TvTransportTarget.Menu(menu),
                    focus = focus,
                    enabled = enabled,
                    isOpen = openMenu == menu,
                    onClick = { onOpenMenu(menu) },
                    onMoveUp = onMoveUp,
                    onMoveDown = onMoveDown,
                    onFocusedTarget = onFocusedTarget,
                    modifier = Modifier.onPlaced { onMenuPlaced(menu, it.positionInRoot().x.toInt()) },
                )
            }
        }
        if (onNextEpisode != null) {
            TvPlayerButton(
                label = stringResource(if (picksAnother) CommonR.string.upNext_pickAnother else CommonR.string.settings_playback_nextEpisode),
                icon = Icons.Rounded.SkipNext,
                target = TvTransportTarget.NextEpisode,
                focus = focus,
                enabled = enabled,
                onClick = onNextEpisode,
                onMoveUp = onMoveUp,
                onMoveDown = onMoveDown,
                onFocusedTarget = onFocusedTarget,
            )
        }
    }
}

private val TvPlayerMenu.icon: ImageVector
    get() = when (this) {
        TvPlayerMenu.Info -> Icons.Rounded.Info
        TvPlayerMenu.Audio -> Icons.AutoMirrored.Rounded.VolumeUp
        TvPlayerMenu.Subtitles -> Icons.Rounded.Subtitles
        TvPlayerMenu.Playback -> Icons.Rounded.Tune
    }

internal val TvPlayerMenu.labelRes: Int
    get() = when (this) {
        TvPlayerMenu.Info -> CommonR.string.options_tabInfo
        TvPlayerMenu.Audio -> CommonR.string.options_tabAudio
        TvPlayerMenu.Subtitles -> CommonR.string.options_tabSubtitles
        TvPlayerMenu.Playback -> CommonR.string.player_hud_playback
    }

/** The open menu's button: lighter than rest, darker than focus. */
private val OpenMenuFill = Color.White.copy(alpha = 0.26f)

/** A button of the player's row: a capsule with its icon and name. */
@Composable
internal fun TvPlayerButton(
    label: String,
    icon: ImageVector,
    target: TvTransportTarget,
    focus: TvTransportFocus,
    enabled: Boolean,
    onClick: () -> Unit,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onFocusedTarget: (TvTransportTarget) -> Unit,
    modifier: Modifier = Modifier,
    isOpen: Boolean = false,
    /** Stands out from the picture, for a button that comes by itself. */
    isProminent: Boolean = false,
    /** Drawn as the target of OK while the picture has the remote. */
    isLit: Boolean = false,
    /** For a button that leaves by itself: how much of its time is over. Drawn like the skip pills' fill. */
    progress: (() -> Float)? = null,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val hasFocus by interactionSource.collectIsFocusedAsState()
    val isFocused = hasFocus || isLit
    LaunchedEffect(hasFocus) {
        if (hasFocus) onFocusedTarget(target)
    }
    // The color changes at once. Animated, it would trail behind the row as
    // the rows open, and look as if the button slid.
    val fill = when {
        isFocused && progress == null -> Color.White
        isOpen -> OpenMenuFill
        isProminent -> Color.Black.copy(alpha = 0.8f)
        else -> TvPlayerChrome.ButtonRest
    }
    val tint = if (isFocused && progress == null) Color.Black else Color.White
    val shape = RoundedCornerShape(percent = 50)
    Row(
        modifier = modifier
            .height(TvPlayerMetrics.ButtonHeight)
            .background(fill, shape)
            .then(
                if (progress == null) Modifier else Modifier.clip(shape).drawBehind {
                    drawRect(
                        Color.White.copy(alpha = if (isFocused) 0.40f else 0.14f),
                        size = size.copy(width = size.width * progress().coerceIn(0f, 1f)),
                    )
                },
            )
            .then(
                if (isFocused) {
                    if (progress == null) Modifier else Modifier.border(1.5.dp, Color.White, shape)
                } else Modifier.border(0.75.dp, if (isProminent) Color.White.copy(alpha = 0.6f) else TvPlayerChrome.ButtonRing, shape),
            )
            .focusRequester(focus.requester(target))
            .focusable(enabled = enabled, interactionSource = interactionSource)
            .onPreviewKeyEvent { event ->
                val key = event.key
                val select = key == Key.DirectionCenter || key == Key.Enter || key == Key.NumPadEnter
                if (!select && key != Key.DirectionUp && key != Key.DirectionDown) return@onPreviewKeyEvent false
                if (event.type == KeyEventType.KeyDown) {
                    if (key == Key.DirectionDown && event.nativeKeyEvent.repeatCount == 0) onMoveDown()
                } else if (event.type == KeyEventType.KeyUp && event.nativeKeyEvent.downTime != focus.arrivedBy) {
                    if (select) onClick() else if (key == Key.DirectionUp) onMoveUp()
                }
                true
            }
            .semantics(mergeDescendants = true) {
                contentDescription = label
                role = Role.Button
                // Lit, it answers OK over the bare picture without focus.
                if (enabled || isLit) onAccessibilityClick {
                    onClick()
                    true
                } else disabled()
            }
            .padding(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(imageVector = icon, contentDescription = null, tint = tint, modifier = Modifier.size(16.dp))
        Text(text = label, style = TvPlayerType.ControlLabel.copy(color = tint), maxLines = 1)
    }
}
