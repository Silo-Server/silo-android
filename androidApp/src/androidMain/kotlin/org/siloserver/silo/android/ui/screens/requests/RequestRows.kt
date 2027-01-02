package org.siloserver.silo.android.ui.screens.requests

import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.android.ui.components.SiloDropdownMenuItem
import org.siloserver.silo.android.ui.components.SiloDropdownMenu
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.AnchoredDraggableState
import androidx.compose.foundation.gestures.DraggableAnchors
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.anchoredDraggable
import androidx.compose.foundation.gestures.animateTo
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.filterNotNull
import org.siloserver.silo.android.ui.theme.SiloBorder
import org.siloserver.silo.android.ui.theme.SiloOnSurface
import org.siloserver.silo.android.ui.theme.SiloSecondaryText
import org.siloserver.silo.android.ui.theme.SiloSurfaceContainer
import org.siloserver.silo.android.ui.theme.SiloSurfaceElevated
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.requests.RequestColors
import org.siloserver.silo.common.requests.RequestRowCopy
import org.siloserver.silo.common.requests.RequestStageTrack
import org.siloserver.silo.common.requests.requestResources
import org.siloserver.silo.common.ui.components.ThumbhashImage
import org.siloserver.silo.model.request.MediaRequest
import org.siloserver.silo.model.request.RequestDisplayState
import org.siloserver.silo.model.request.RequestProgress
import org.siloserver.silo.model.request.requestPosterUrl

/**
 * One request in a grouped list: poster, title, meta line, the stage track,
 * and a status line. The trailing slot is Open (in the library) or a
 * disclosure chevron. While the request waits for approval, a swipe reveals a
 * Cancel button and a long press offers the same in a menu.
 */
@Composable
internal fun MyRequestRow(
    record: MediaRequest,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
    isBusy: Boolean = false,
    onOpenInLibrary: (() -> Unit)? = null,
    onCancel: (() -> Unit)? = null,
    /** Whether a swipe has the row's Cancel button showing; the list keeps one row open at a time. */
    cancelRevealed: Boolean = false,
    onCancelRevealedChange: (Boolean) -> Unit = {},
    /** Offered only on a failed request that delivered nothing; the caller confirms first. */
    onRemove: (() -> Unit)? = null,
    showDivider: Boolean = false,
) {
    val progress = RequestProgress.of(record)
    var menuOpen by remember { mutableStateOf(false) }
    SwipeToRevealCancel(
        isOpen = cancelRevealed,
        onOpenChange = onCancelRevealedChange,
        onCancel = onCancel?.takeUnless { isBusy },
        modifier = modifier,
    ) {
        Column(modifier = Modifier.background(SiloSurfaceContainer)) {
            if (showDivider) HorizontalDivider(modifier = Modifier.padding(start = 74.dp), color = SiloBorder.copy(alpha = 0.55f))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .alpha(if (isBusy) 0.45f else 1f)
                        .combinedClickable(
                            enabled = !isBusy,
                            onClick = { if (cancelRevealed) onCancelRevealedChange(false) else onOpen() },
                            onLongClick = if (onCancel != null || onRemove != null) ({ menuOpen = true }) else null,
                        ),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RequestRowPoster(record.posterPath)
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = record.title,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = SiloOnSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = RequestRowCopy.meta(requestResources(), record, progress),
                            fontSize = 12.sp,
                            color = SiloSecondaryText,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                        RequestStageTrack(progress = progress, modifier = Modifier.padding(top = 9.dp))
                        RequestStatusLabel(
                            progress = progress,
                            text = RequestRowCopy.status(record, progress).text(),
                            fontWeight = FontWeight.SemiBold,
                            color = SiloOnSurface,
                            maxLines = 2,
                            modifier = Modifier.padding(top = 6.dp),
                        )
                    }
                }
                when {
                    onOpenInLibrary != null && progress.display == RequestDisplayState.InLibrary ->
                        RequestCapsuleButton(title = stringResource(CommonR.string.requests_row_open), icon = Icons.AutoMirrored.Filled.OpenInNew, onClick = onOpenInLibrary)
                    onRemove != null && !isBusy ->
                        RequestCapsuleButton(title = stringResource(CommonR.string.requests_row_remove), icon = Icons.Outlined.Delete, onClick = onRemove)
                    else -> Text(text = forwardChevron(), fontSize = 20.sp, color = SiloSecondaryText.copy(alpha = 0.7f))
                }
            }
            SiloDropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                onCancel?.let { RoseMenuItem(stringResource(CommonR.string.requests_action_cancel), Icons.Filled.Close) { menuOpen = false; it() } }
                onRemove?.let { RoseMenuItem(stringResource(CommonR.string.requests_row_removeRequest), Icons.Outlined.Delete) { menuOpen = false; it() } }
            }
        }
    }
}

/**
 * Swiping [content] toward its start edge uncovers a Cancel button and stops
 * there, however far or fast the swipe. Only tapping the button cancels.
 */
@Composable
private fun SwipeToRevealCancel(
    isOpen: Boolean,
    onOpenChange: (Boolean) -> Unit,
    /** Null while the row can't be cancelled, which closes it and turns the swipe off. */
    onCancel: (() -> Unit)?,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val canCancel = onCancel != null
    val state = remember { AnchoredDraggableState(initialValue = false) }
    val latestOpenChange by rememberUpdatedState(onOpenChange)
    LaunchedEffect(state) {
        // Reports the first value too, since a row that comes back into the list starts closed. Waits
        // out the closing slide, so a row caught partway and let go open is reported open again.
        snapshotFlow { state.settledValue.takeUnless { state.isAnimationRunning } }
            .filterNotNull()
            .collect { latestOpenChange(it) }
    }
    val mayStayOpen = isOpen && canCancel
    LaunchedEffect(mayStayOpen) {
        if (!mayStayOpen) state.animateTo(false)
    }
    Box(modifier) {
        if (onCancel != null) {
            Box(Modifier.matchParentSize().background(RequestColors.Rose), contentAlignment = Alignment.CenterEnd) {
                Row(
                    modifier = Modifier
                        .fillMaxHeight()
                        .onSizeChanged { size ->
                            state.updateAnchors(DraggableAnchors { false at 0f; true at -size.width.toFloat() })
                        }
                        // Covered by the row until it is open, so a screen reader skips it.
                        .then(if (isOpen) Modifier.clickable(role = Role.Button) { onOpenChange(false); onCancel() } else Modifier.clearAndSetSemantics {})
                        .padding(horizontal = 20.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(Icons.Filled.Close, contentDescription = null, tint = Color.White, modifier = Modifier.size(18.dp))
                    Text(stringResource(CommonR.string.requests_row_swipeCancel), color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                }
            }
        }
        Box(
            Modifier
                .offset { IntOffset(state.offset.takeUnless { it.isNaN() }?.roundToInt() ?: 0, 0) }
                .anchoredDraggable(state, Orientation.Horizontal, enabled = canCancel),
        ) { content() }
    }
}

@Composable
private fun RoseMenuItem(label: String, icon: ImageVector, onClick: () -> Unit) {
    SiloDropdownMenuItem(
        text = { Text(label, color = RequestColors.Rose) },
        leadingIcon = { Icon(icon, contentDescription = null, tint = RequestColors.Rose) },
        onClick = onClick,
    )
}

private fun Modifier.rowClickable(enabled: Boolean, onClick: () -> Unit): Modifier =
    clip(RoundedCornerShape(8.dp)).combinedClickable(enabled = enabled, onClick = onClick)

@Composable
internal fun RequestRowPoster(path: String?) {
    Box(
        modifier = Modifier
            .size(width = 46.dp, height = 69.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(SiloSurfaceElevated),
    ) {
        requestPosterUrl(path)?.let { url ->
            ThumbhashImage(
                url = url,
                thumbhash = null,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.matchParentSize(),
            )
        }
    }
}

@Composable
internal fun RequestCapsuleButton(title: String, icon: ImageVector, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(RequestChromeSelectedFill)
            .rowClickable(enabled = true, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(icon, contentDescription = null, tint = SiloOnSurface, modifier = Modifier.size(14.dp))
        Text(title, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = SiloOnSurface)
    }
}
