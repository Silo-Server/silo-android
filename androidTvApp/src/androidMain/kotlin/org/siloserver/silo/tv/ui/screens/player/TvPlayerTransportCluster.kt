package org.siloserver.silo.tv.ui.screens.player

import org.siloserver.silo.companion.CompanionOffer
import org.siloserver.silo.common.companion.labelRes
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.material.icons.rounded.FormatQuote
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.annotation.StringRes
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Close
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.tv.ui.components.TvSeekIntervalIcon

/**
 * One focus requester per transport control, kept by the overlay so a closing
 * menu can hand focus back to the button that opened it.
 */
@Stable
internal class TvTransportFocus {
    private val requesters = mutableMapOf<TvTransportTarget, FocusRequester>()

    fun requester(target: TvTransportTarget): FocusRequester = requesters.getOrPut(target) { FocusRequester() }
}

/**
 * Bottom transport row mirroring `iosApp/.../tvOS/TVPlayerTransportCluster.swift`.
 *
 * Skip back, play/pause and skip forward on the left; on the right Up Next,
 * the player menus (Audio, Subtitles, Catch Up, Playback) and Close. The menu
 * buttons carry their name beside the icon; the others are discs. A row that
 * runs out of room drops the menu icons, then the names ([tvMenuButtonStyle]). At rest every
 * button is a dark disc with a faint ring, so it reads over a letterbox bar as
 * well as over the picture. Focus inverts to Paper with an Ink glyph, never a
 * scale. While a menu is open the row stays on screen out of the focus graph,
 * and the open menu's button keeps a light wash.
 */
@Composable
internal fun TvPlayerTransportCluster(
    isPlaying: Boolean,
    onSkipBack: () -> Unit,
    onPlayPause: () -> Unit,
    onSkipForward: () -> Unit,
    menus: List<TvPlayerMenu>,
    /** The menu open above the row, or null. */
    openMenu: TvPlayerMenu?,
    onOpenMenu: (TvPlayerMenu) -> Unit,
    /** What the Catch Up button opens, which names it. */
    catchUp: CompanionOffer = CompanionOffer.None,
    /**
     * Non-null only when there is a next episode to show. Mirrors
     * silo-apple#86: the automatic trigger fires at the credits, and this lets
     * a viewer who is already done reach it early.
     */
    onUpNext: (() -> Unit)? = null,
    onClose: () -> Unit,
    focus: TvTransportFocus,
    onMoveUpToScrubber: () -> Unit,
    /** Reports each control as it takes focus. */
    onFocusedTarget: (TvTransportTarget) -> Unit = {},
    modifier: Modifier = Modifier,
    // Resolved video intervals behind [onSkipBack]/[onSkipForward].
    skipBackSeconds: Int = 10,
    skipForwardSeconds: Int = 30,
) {
    val enabled = openMenu == null
    // The groups sit at opposite ends of the row. Left/Right cross the gap
    // between them explicitly; a plain search from skip-forward can land on
    // the scrubber above instead.
    val firstSecondary = when {
        onUpNext != null -> TvTransportTarget.UpNext
        menus.isNotEmpty() -> TvTransportTarget.Menu(menus.first())
        else -> TvTransportTarget.Close
    }
    val skipForwardFocus = focus.requester(TvTransportTarget.SkipForward)
    fun leftNeighborOf(target: TvTransportTarget) = skipForwardFocus.takeIf { target == firstSecondary }
    val labels = menus.associateWith { stringResource(it.labelRes(catchUp)) }
    BoxWithConstraints(modifier = modifier.fillMaxWidth()) {
        val style = rememberMenuButtonStyle(
            available = maxWidth,
            labels = labels.values.toList(),
            // Skip back, Play, skip forward and Close, and Up Next while there is one.
            discs = if (onUpNext != null) 5 else 4,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TransportButton(
                    target = TvTransportTarget.SkipBack,
                    focus = focus,
                    enabled = enabled,
                    seekGlyph = SeekGlyph(forward = false, seconds = skipBackSeconds),
                    description = pluralStringResource(CommonR.plurals.player_audio_skipBack, skipBackSeconds, skipBackSeconds),
                    onClick = onSkipBack,
                    onMoveUp = onMoveUpToScrubber,
                    onFocusedTarget = onFocusedTarget,
                )
                DockGap()
                TransportButton(
                    target = TvTransportTarget.PlayPause,
                    focus = focus,
                    enabled = enabled,
                    icon = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                    description = stringResource(
                        if (isPlaying) CommonR.string.player_audio_pause else CommonR.string.player_audio_play,
                    ),
                    onClick = onPlayPause,
                    isPrimary = true,
                    onMoveUp = onMoveUpToScrubber,
                    onFocusedTarget = onFocusedTarget,
                )
                DockGap()
                TransportButton(
                    target = TvTransportTarget.SkipForward,
                    focus = focus,
                    enabled = enabled,
                    seekGlyph = SeekGlyph(forward = true, seconds = skipForwardSeconds),
                    description = pluralStringResource(CommonR.plurals.player_audio_skipForward, skipForwardSeconds, skipForwardSeconds),
                    onClick = onSkipForward,
                    rightNeighbor = focus.requester(firstSecondary),
                    onMoveUp = onMoveUpToScrubber,
                    onFocusedTarget = onFocusedTarget,
                )
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                onUpNext?.let { showUpNext ->
                    TransportButton(
                        target = TvTransportTarget.UpNext,
                        focus = focus,
                        enabled = enabled,
                        icon = Icons.Rounded.SkipNext,
                        description = stringResource(CommonR.string.player_audio_upNext),
                        onClick = showUpNext,
                        leftNeighbor = leftNeighborOf(TvTransportTarget.UpNext),
                        onMoveUp = onMoveUpToScrubber,
                        onFocusedTarget = onFocusedTarget,
                    )
                    DockGap()
                }
                menus.forEach { menu ->
                    // Keyed, so a button that appears ahead of the focused one
                    // does not take over its slot and its focus.
                    key(menu) {
                        val target = TvTransportTarget.Menu(menu)
                        TransportButton(
                            target = target,
                            focus = focus,
                            enabled = enabled,
                            icon = menu.icon(catchUp).takeIf { style != TvMenuButtonStyle.Label },
                            description = labels.getValue(menu),
                            label = labels.getValue(menu).takeIf { style != TvMenuButtonStyle.Icon },
                            isOpen = openMenu == menu,
                            onClick = { onOpenMenu(menu) },
                            leftNeighbor = leftNeighborOf(target),
                            onMoveUp = onMoveUpToScrubber,
                            onFocusedTarget = onFocusedTarget,
                        )
                        DockGap()
                    }
                }
                TransportButton(
                    target = TvTransportTarget.Close,
                    focus = focus,
                    enabled = enabled,
                    icon = Icons.Rounded.Close,
                    description = stringResource(CommonR.string.player_audio_close),
                    onClick = onClose,
                    leftNeighbor = leftNeighborOf(TvTransportTarget.Close),
                    onMoveUp = onMoveUpToScrubber,
                    onFocusedTarget = onFocusedTarget,
                )
            }
        }
    }
}

/** Measures the row with every label in the current language and text size. */
@Composable
private fun rememberMenuButtonStyle(available: Dp, labels: List<String>, discs: Int): TvMenuButtonStyle {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val labelStyle = TvPlayerType.ButtonLabel
    return remember(available, labels, discs, density, measurer, labelStyle) {
        with(density) {
            val disc = tvTransportControlMetrics(isPrimary = false)
            val primary = tvTransportControlMetrics(isPrimary = true)
            // One gap after every button but the last of each group, and one between the groups.
            val gaps = DockGapWidth * (discs + labels.size - 1)
            tvMenuButtonStyle(
                available = available.toPx(),
                others = (disc.buttonSizeDp.dp * (discs - 1) + primary.buttonSizeDp.dp + gaps).toPx(),
                labels = labels.map { measurer.measure(it, labelStyle, softWrap = false).size.width.toFloat() },
                icon = (disc.symbolSizeDp.dp + ButtonIconGap).toPx(),
                padding = (ButtonLabelPadding * 2 + ButtonLabelEnd).toPx(),
            )
        }
    }
}

private fun TvPlayerMenu.icon(catchUp: CompanionOffer): ImageVector = when (this) {
    TvPlayerMenu.Info -> Icons.Rounded.Info
    TvPlayerMenu.Audio -> Icons.AutoMirrored.Rounded.VolumeUp
    TvPlayerMenu.Subtitles -> Icons.Rounded.Subtitles
    TvPlayerMenu.CatchUp -> if (catchUp == CompanionOffer.JustSaid) Icons.Rounded.FormatQuote else Icons.Rounded.AutoAwesome
    TvPlayerMenu.Playback -> Icons.Rounded.Tune
}

@StringRes
internal fun TvPlayerMenu.labelRes(catchUp: CompanionOffer = CompanionOffer.CatchUp): Int = when (this) {
    TvPlayerMenu.Info -> CommonR.string.options_tabInfo
    TvPlayerMenu.Audio -> CommonR.string.options_tabAudio
    TvPlayerMenu.Subtitles -> CommonR.string.options_tabSubtitles
    TvPlayerMenu.CatchUp -> catchUp.labelRes
    TvPlayerMenu.Playback -> CommonR.string.player_hud_playback
}

/** The open menu's button: lighter than rest, darker than focus. */
private val OpenMenuFill = Color.White.copy(alpha = 0.22f)

private val DockGapWidth = 10.dp
private val ButtonLabelPadding = 15.dp
private val ButtonIconGap = 8.dp
private val ButtonLabelEnd = 2.dp

@Composable
private fun DockGap() {
    Spacer(modifier = Modifier.size(width = DockGapWidth, height = 1.dp))
}

@Composable
private fun TransportButton(
    target: TvTransportTarget,
    focus: TvTransportFocus,
    enabled: Boolean,
    description: String,
    onClick: () -> Unit,
    onMoveUp: () -> Unit,
    onFocusedTarget: (TvTransportTarget) -> Unit,
    icon: ImageVector? = null,
    seekGlyph: SeekGlyph? = null,
    // Explicit Left/Right targets where the default search would go astray.
    leftNeighbor: FocusRequester? = null,
    rightNeighbor: FocusRequester? = null,
    isPrimary: Boolean = false,
    // Shown beside the glyph; null keeps the button a disc.
    label: String? = null,
    isOpen: Boolean = false,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    LaunchedEffect(isFocused) {
        if (isFocused) onFocusedTarget(target)
    }

    // Uniform sizes across all buttons so the row reads as one transport group.
    val metrics = tvTransportControlMetrics(isPrimary)
    val buttonSize = metrics.buttonSizeDp.dp
    val symbolSize = metrics.symbolSizeDp.dp
    val shape = RoundedCornerShape(percent = 50)

    // Focus inverts the disc to Paper — no scale, so a button never crosses
    // its own hit target or nudges its neighbours.
    val fill by animateColorAsState(
        targetValue = when {
            isFocused -> TvPlayerChrome.Paper
            isOpen -> OpenMenuFill
            else -> TvPlayerChrome.ButtonRest
        },
        animationSpec = tween(120),
        label = "transportBg",
    )
    val tint = if (isFocused) TvPlayerChrome.Ink else TvPlayerChrome.Paper

    Row(
        modifier = Modifier
            .height(buttonSize)
            .widthIn(min = buttonSize)
            .then(if (isFocused) Modifier.shadow(10.dp, shape, clip = false) else Modifier)
            .clip(shape)
            .background(fill)
            .then(if (isFocused) Modifier else Modifier.border(1.dp, TvPlayerChrome.ButtonRing, shape))
            .focusRequester(focus.requester(target))
            .focusProperties {
                leftNeighbor?.let { left = it }
                rightNeighbor?.let { right = it }
            }
            .focusable(enabled = enabled, interactionSource = interactionSource)
            .onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyUp) return@onPreviewKeyEvent false
                when (event.key) {
                    Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> {
                        onClick()
                        true
                    }
                    Key.DirectionUp -> {
                        onMoveUp()
                        true
                    }
                    else -> false
                }
            }
            .semantics {
                contentDescription = description
                role = Role.Button
            }
            .padding(horizontal = if (label != null) ButtonLabelPadding else 0.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (seekGlyph != null) {
            TvSeekIntervalIcon(
                forward = seekGlyph.forward,
                seconds = seekGlyph.seconds,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(symbolSize),
            )
        } else if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(symbolSize),
            )
        }
        if (label != null) {
            if (icon != null) Spacer(Modifier.width(ButtonIconGap))
            Text(
                text = label,
                style = TvPlayerType.ButtonLabel.copy(color = tint),
                maxLines = 1,
                modifier = Modifier.padding(end = ButtonLabelEnd),
            )
        }
    }
}

/** A relative-seek button's glyph: the interval it actually skips. */
private data class SeekGlyph(val forward: Boolean, val seconds: Int)
