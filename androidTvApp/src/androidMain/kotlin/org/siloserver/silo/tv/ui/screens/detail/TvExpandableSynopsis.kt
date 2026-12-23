package org.siloserver.silo.tv.ui.screens.detail

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.layout
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import androidx.tv.material3.Text
import kotlinx.coroutines.launch
import org.siloserver.silo.tv.ui.components.TvDialogDefaults
import org.siloserver.silo.tv.ui.components.TvSquareToggleButton
import org.siloserver.silo.tv.ui.components.rememberTvDialogInitialFocus
import org.siloserver.silo.tv.ui.components.tvDialogSurface
import org.siloserver.silo.tv.ui.focus.claimFocusOrReport
import org.siloserver.silo.tv.ui.focus.tvModalFocusBoundary
import org.siloserver.silo.tv.ui.screens.player.TvPlayerChrome
import org.siloserver.silo.tv.ui.screens.player.TvPlayerType
import org.siloserver.silo.common.R as CommonR

/** Also used for an episode name when its synopsis is hidden. */
internal val TvSynopsisPreviewStyle = TextStyle(
    fontWeight = FontWeight.Normal,
    fontSize = 13.sp,
    lineHeight = 17.5.sp,
    color = Color.White.copy(alpha = 0.92f),
    textAlign = TextAlign.Start,
)

/**
 * Only a clipped preview takes focus. Measure the actual preview, including
 * any episode name, with the same space available before and after focus.
 */
@Composable
internal fun TvExpandableSynopsis(
    overview: String,
    tagline: String?,
    modifier: Modifier = Modifier,
    collapsedMaxLines: Int = 3,
    dialogTitle: String? = null,
    previewText: String = overview,
) {
    require(collapsedMaxLines > 0) { "collapsedMaxLines must be positive" }

    // Neither is keyed to the text: a translation that lands must not take the
    // focus or close the dialog. Each new text is measured again below.
    var truncated by remember { mutableStateOf(false) }
    var showFullSynopsis by remember(dialogTitle) { mutableStateOf(false) }
    val synopsisFocus = remember { FocusRequester() }
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    val highlighted = truncated && isFocused && !showFullSynopsis
    val focusHighlight = if (highlighted) {
        val shape = RoundedCornerShape(10.dp)
        Modifier.background(TvPlayerChrome.Paper, shape).border(1.dp, Color.White, shape)
    } else {
        Modifier
    }
    val expand = if (truncated) {
        Modifier.focusRequester(synopsisFocus)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                role = Role.Button,
                onClickLabel = stringResource(CommonR.string.downloads_entry_expand),
            ) { showFullSynopsis = true }
    } else {
        Modifier
    }

    Text(
        text = previewText,
        style = TvSynopsisPreviewStyle,
        color = if (highlighted) TvPlayerChrome.Ink else TvSynopsisPreviewStyle.color,
        maxLines = collapsedMaxLines,
        overflow = TextOverflow.Ellipsis,
        onTextLayout = { truncated = it.hasVisualOverflow },
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 36.dp)
            .then(focusHighlight)
            .then(expand)
            .padding(horizontal = 12.dp)
            // Episode tabs leave only 38dp. Give the lines priority over padding.
            .layout { measurable, constraints ->
                val text = measurable.measure(constraints.copy(minHeight = 0))
                val height = constraints.constrainHeight(text.height + 10.dp.roundToPx())
                layout(text.width, height) { text.placeRelative(0, (height - text.height) / 2) }
            },
    )

    if (showFullSynopsis) {
        TvSynopsisDialog(
            title = dialogTitle,
            overview = overview,
            tagline = tagline,
            onDismiss = { showFullSynopsis = false },
        )
        DisposableEffect(Unit) {
            onDispose {
                synopsisFocus.claimFocusOrReport(
                    target = "detail_synopsis",
                    action = "popup_dismissed",
                )
            }
        }
    }
}

@Composable
private fun TvSynopsisDialog(
    title: String?,
    overview: String,
    tagline: String?,
    onDismiss: () -> Unit,
) {
    Popup(
        alignment = Alignment.Center,
        onDismissRequest = onDismiss,
        properties = PopupProperties(focusable = true, dismissOnBackPress = true),
    ) {
        val closeFocus = remember { FocusRequester() }
        val scrollState = rememberScrollState()
        val scope = rememberCoroutineScope()
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(TvDialogDefaults.Scrim)
                .padding(horizontal = 48.dp, vertical = 52.dp),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                modifier = Modifier
                    .width(540.dp)
                    .tvDialogSurface()
                    .tvModalFocusBoundary()
                    .then(rememberTvDialogInitialFocus(closeFocus))
                    .onPreviewKeyEvent { event ->
                        when (event.key) {
                            Key.DirectionUp, Key.DirectionDown -> {
                                if (event.type == KeyEventType.KeyDown) {
                                    val direction = if (event.key == Key.DirectionDown) 1 else -1
                                    val step = scrollState.viewportSize * 0.65f
                                    scope.launch { scrollState.animateScrollBy(direction * step) }
                                }
                                true
                            }
                            Key.Escape -> {
                                if (event.type == KeyEventType.KeyUp) onDismiss()
                                true
                            }
                            else -> false
                        }
                    }
                    .padding(horizontal = 28.dp, vertical = 24.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(20.dp),
                ) {
                    Text(
                        text = title?.trim()?.takeIf { it.isNotEmpty() }
                            ?: stringResource(CommonR.string.curation_fieldOverview),
                        modifier = Modifier.weight(1f).semantics { heading() },
                        style = TvPlayerType.ConfirmTitle,
                        textAlign = TextAlign.Start,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    TvSquareToggleButton(
                        modifier = Modifier.size(32.dp),
                        icon = Icons.Rounded.Close,
                        iconActive = Icons.Rounded.Close,
                        isActive = false,
                        contentDescription = stringResource(CommonR.string.player_menu_close),
                        onClick = onDismiss,
                        focusRequester = closeFocus,
                    )
                }
                // Let short descriptions size the card. Only the body scrolls,
                // keeping Close in place and reachable with Select throughout.
                Column(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .fillMaxWidth()
                        .synopsisScrollIndicators(scrollState)
                        .verticalScroll(scrollState),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    tagline?.trim()?.takeIf { it.isNotEmpty() }?.let { line ->
                        Text(
                            text = line,
                            style = TvPlayerType.Body,
                            fontWeight = FontWeight.Medium,
                            textAlign = TextAlign.Start,
                        )
                    }
                    Text(
                        text = overview,
                        style = TvPlayerType.Body,
                        fontSize = 17.sp,
                        lineHeight = 25.sp,
                        textAlign = TextAlign.Start,
                        color = TvPlayerChrome.Paper,
                    )
                }
            }
        }
    }
}

/** Fade cut lines at the edges and draw the thumb in the card's end padding. */
private fun Modifier.synopsisScrollIndicators(state: ScrollState) = drawWithCache {
    val fade = 20.dp.toPx().coerceAtMost(size.height / 3)
    val clear = TvPlayerChrome.Card.copy(alpha = 0f)
    val top = Brush.verticalGradient(listOf(TvPlayerChrome.Card, clear), endY = fade)
    val bottom = Brush.verticalGradient(listOf(clear, TvPlayerChrome.Card), startY = size.height - fade)
    val width = 3.dp.toPx()
    val inset = 12.dp.toPx()
    val x = if (layoutDirection == LayoutDirection.Ltr) size.width + inset else -inset - width
    val radius = CornerRadius(width / 2)
    onDrawWithContent {
        drawContent()
        if (state.maxValue <= 0 || size.height <= 0f) return@onDrawWithContent
        if (state.canScrollBackward) drawRect(top)
        if (state.canScrollForward) drawRect(bottom)
        val thumb = (size.height * size.height / (size.height + state.maxValue))
            .coerceAtLeast(20.dp.toPx()).coerceAtMost(size.height)
        val y = (size.height - thumb) * state.value / state.maxValue
        drawRoundRect(TvPlayerChrome.PanelStroke, Offset(x, 0f), Size(width, size.height), radius)
        drawRoundRect(TvPlayerChrome.Graphite, Offset(x, y), Size(width, thumb), radius)
    }
}
