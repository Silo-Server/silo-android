package org.siloserver.silo.android.ui.screens.detail

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import org.siloserver.silo.android.ui.components.SiloDropdownMenu
import org.siloserver.silo.android.ui.components.SiloDropdownMenuItem
import org.siloserver.silo.android.ui.theme.SiloAccent
import org.siloserver.silo.android.ui.theme.SiloDetailActionControl
import org.siloserver.silo.android.ui.theme.SiloDetailActionControlActive
import org.siloserver.silo.common.i18n.LocaleFormat
import kotlin.math.roundToInt
import org.siloserver.silo.common.R as CommonR

/** What the page can do with a download that exists. Cancel and Delete ask first. */
class DetailDownloadActions(
    val onCancel: () -> Unit,
    /** Null while its series' storage limit holds the download back. */
    val onPause: (() -> Unit)?,
    val onResume: () -> Unit,
    val onDelete: () -> Unit,
    val onRetry: () -> Unit,
    /** Retry opens the quality picker instead of repeating the download as it was. */
    val retriesWithOptions: Boolean,
    /** Clears a failed download, which has no file left to lose. */
    val onRemove: () -> Unit,
)

/**
 * The action row's Download control for one title: a tap starts a download, or
 * opens the menu for the one it already has.
 */
@Composable
internal fun DownloadButton(
    state: DetailDownloadState,
    /** Null while the title has no download. */
    actions: DetailDownloadActions?,
    onStart: () -> Unit,
    enabled: Boolean = true,
) {
    var showMenu by remember { mutableStateOf(false) }
    Box {
        DownloadCircleButton(
            state = state,
            enabled = enabled,
            onClick = { if (state.phase == DetailDownloadPhase.None || actions == null) onStart() else showMenu = true },
        )
        if (actions != null) {
            SiloDropdownMenu(
                expanded = showMenu && state.phase != DetailDownloadPhase.None,
                onDismissRequest = { showMenu = false },
            ) {
                DownloadMenuItems(state.phase, actions, dismiss = { showMenu = false })
            }
        }
    }
}

/** What a download's state offers: Pause or Resume and Cancel while it runs, Delete once it is saved, Retry and Remove after it fails. */
@Composable
internal fun DownloadMenuItems(phase: DetailDownloadPhase, actions: DetailDownloadActions, dismiss: () -> Unit) {
    @Composable
    fun Item(@StringRes label: Int, destructive: Boolean = false, onClick: () -> Unit) = SiloDropdownMenuItem(
        text = { Text(stringResource(label)) },
        destructive = destructive,
        onClick = {
            dismiss()
            onClick()
        },
    )
    when (phase) {
        DetailDownloadPhase.None -> Unit
        DetailDownloadPhase.Preparing, DetailDownloadPhase.Downloading, DetailDownloadPhase.Paused -> {
            if (phase == DetailDownloadPhase.Downloading) actions.onPause?.let { Item(CommonR.string.downloads_action_pause, onClick = it) }
            if (phase == DetailDownloadPhase.Paused) Item(CommonR.string.downloads_action_resume, onClick = actions.onResume)
            Item(CommonR.string.audiobook_detail_cancelDownload, destructive = true, onClick = actions.onCancel)
        }
        DetailDownloadPhase.Downloaded ->
            Item(CommonR.string.downloads_action_delete, destructive = true, onClick = actions.onDelete)
        DetailDownloadPhase.Failed -> {
            Item(
                if (actions.retriesWithOptions) CommonR.string.downloads_action_retryWithOptions else CommonR.string.common_retry,
                onClick = actions.onRetry,
            )
            Item(CommonR.string.downloads_action_remove, destructive = true, onClick = actions.onRemove)
        }
    }
}

/** 42dp circle styled like the [CircleActionButton]s beside it, showing where the download is. */
@Composable
internal fun DownloadCircleButton(
    state: DetailDownloadState,
    onClick: () -> Unit,
    enabled: Boolean = true,
) {
    val clickable = enabled && LocalDetailActionsReady.current
    val phase = state.phase
    val percent = LocaleFormat.integer(((state.progress ?: 0f) * 100).roundToInt())
    val label = stringResource(
        when (phase) {
            DetailDownloadPhase.None -> CommonR.string.detail_download
            DetailDownloadPhase.Preparing -> CommonR.string.downloads_action_preparingLabel
            DetailDownloadPhase.Downloading -> CommonR.string.downloads_status_downloading
            DetailDownloadPhase.Paused -> CommonR.string.downloads_action_pausedLabel
            DetailDownloadPhase.Downloaded -> CommonR.string.detail_downloaded
            DetailDownloadPhase.Failed -> CommonR.string.downloads_action_failedLabel
        },
    )
    val progressValue = stringResource(CommonR.string.downloads_action_progressValue, percent)
    Box(
        modifier = Modifier
            .size(42.dp)
            .alpha(if (clickable) 1f else DetailActionDisabledAlpha)
            .clip(CircleShape)
            .background(if (phase == DetailDownloadPhase.None) SiloDetailActionControl else SiloDetailActionControlActive)
            .clickable(enabled = clickable, onClick = onClick)
            .semantics {
                contentDescription = label
                if (phase == DetailDownloadPhase.Downloading || phase == DetailDownloadPhase.Paused) stateDescription = progressValue
            },
        contentAlignment = Alignment.Center,
    ) {
        when (phase) {
            DetailDownloadPhase.None -> {
                // How much of a series is saved.
                state.progress?.let { ProgressRing(it) }
                Icon(Icons.Filled.Download, contentDescription = null, tint = Color.White, modifier = Modifier.size(18.dp))
            }
            DetailDownloadPhase.Preparing ->
                CircularProgressIndicator(modifier = Modifier.size(20.dp), color = Color.White, strokeWidth = 2.dp)
            DetailDownloadPhase.Downloading -> {
                ProgressRing(state.progress ?: 0f)
                Text(
                    text = percent,
                    // Sized to the ring, so a large system font can't push it over the edge.
                    fontSize = with(LocalDensity.current) { 10.dp.toSp() },
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                    modifier = Modifier.clearAndSetSemantics {},
                )
            }
            DetailDownloadPhase.Paused -> {
                ProgressRing(state.progress ?: 0f, color = Color.White.copy(alpha = 0.55f))
                Icon(Icons.Filled.PlayArrow, contentDescription = null, tint = Color.White, modifier = Modifier.size(16.dp))
            }
            DetailDownloadPhase.Downloaded ->
                Icon(Icons.Filled.Check, contentDescription = null, tint = SiloAccent.Mint, modifier = Modifier.size(22.dp))
            DetailDownloadPhase.Failed ->
                Icon(Icons.Outlined.Warning, contentDescription = null, tint = SiloAccent.Amber, modifier = Modifier.size(20.dp))
        }
    }
}

@Composable
private fun ProgressRing(progress: Float, color: Color = Color.White) = CircularProgressIndicator(
    progress = { progress },
    modifier = Modifier.size(30.dp),
    color = color,
    trackColor = Color.White.copy(alpha = 0.2f),
    strokeWidth = 2.dp,
)

/** The caption under the button: a plain "Download" under a tick would misreport the state. */
@get:StringRes
internal val DetailDownloadPhase.caption: Int
    get() = when (this) {
        DetailDownloadPhase.None -> CommonR.string.detail_download
        DetailDownloadPhase.Preparing -> CommonR.string.downloads_caption_preparing
        DetailDownloadPhase.Downloading -> CommonR.string.downloads_status_downloading
        DetailDownloadPhase.Paused -> CommonR.string.downloads_activeRow_paused
        DetailDownloadPhase.Downloaded -> CommonR.string.detail_downloaded
        DetailDownloadPhase.Failed -> CommonR.string.downloads_status_failed
    }

internal val DetailDownloadPhase.captionColor: Color
    get() = when (this) {
        DetailDownloadPhase.None -> Color.White.copy(alpha = 0.60f)
        DetailDownloadPhase.Preparing, DetailDownloadPhase.Downloading, DetailDownloadPhase.Paused -> Color.White.copy(alpha = 0.92f)
        DetailDownloadPhase.Downloaded -> SiloAccent.Mint
        DetailDownloadPhase.Failed -> SiloAccent.Amber
    }
