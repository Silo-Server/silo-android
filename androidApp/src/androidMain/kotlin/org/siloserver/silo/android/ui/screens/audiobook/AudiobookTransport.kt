package org.siloserver.silo.android.ui.screens.audiobook

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import org.siloserver.silo.android.ui.components.LeftToRight
import org.siloserver.silo.android.ui.components.SeekIntervalIcon
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.unit.dp
import org.siloserver.silo.android.ui.layout.resolveAudiobookTransportLayout
import androidx.compose.ui.res.stringResource
import org.siloserver.silo.common.R as CommonR
import androidx.compose.ui.res.pluralStringResource

/**
 * Five-control audiobook transport: prev-chapter · skip-back · play/pause ·
 * skip-forward · next-chapter. Chapter buttons are hidden (not just disabled)
 * when the book has no chapters, so the layout collapses to the classic
 * skip-back / play / skip-forward triple.
 */
@Composable
fun AudiobookTransport(
    isPlaying: Boolean,
    enabled: Boolean,
    hasChapters: Boolean,
    hasNextChapter: Boolean,
    skipBackSeconds: Int,
    skipForwardSeconds: Int,
    onPrevChapter: () -> Unit,
    onSkipBack: () -> Unit,
    onTogglePlay: () -> Unit,
    onSkipForward: () -> Unit,
    onNextChapter: () -> Unit,
    /** The cover accent that fills the play button (Apple `palette.accent`). */
    accent: Color,
    modifier: Modifier = Modifier,
) {
    // iOS AudioTransportControls: HStack spacing 28, onSurface-tinted glyphs;
    // outer chapter buttons ~24dp (.title3), skip buttons ~32dp (.title), and
    // an 82dp cover-accent play circle with a heavy near-black glyph.
    BoxWithConstraints(modifier = modifier.fillMaxWidth()) {
        val layout = resolveAudiobookTransportLayout(
            availableWidthDp = maxWidth.value,
            hasChapters = hasChapters,
        )
        val scrollState = rememberScrollState()
        val rowModifier = if (layout.requiresHorizontalScroll) {
            Modifier
                .fillMaxWidth()
                .horizontalScroll(scrollState)
        } else {
            Modifier.fillMaxWidth()
        }

        LeftToRight {
            Row(
                modifier = rowModifier,
                horizontalArrangement = Arrangement.spacedBy(
                    layout.spacingDp.dp,
                    Alignment.CenterHorizontally,
                ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (hasChapters) {
                    IconButton(
                        onClick = onPrevChapter,
                        enabled = enabled,
                        modifier = Modifier.size(48.dp),
                    ) {
                        Icon(
                            Icons.Filled.SkipPrevious,
                            contentDescription = stringResource(CommonR.string.audiobook_transport_previousChapter),
                            tint = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(24.dp),
                        )
                    }
                }
                IconButton(
                    onClick = onSkipBack,
                    enabled = enabled,
                    modifier = Modifier.size(50.dp),
                ) {
                    SeekIntervalIcon(
                        forward = false,
                        seconds = skipBackSeconds,
                        contentDescription = pluralStringResource(CommonR.plurals.player_skip_back, skipBackSeconds, skipBackSeconds),
                        tint = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.size(32.dp),
                    )
                }
                Box(
                    modifier = Modifier
                        .size(82.dp)
                        .shadow(
                            elevation = 16.dp,
                            shape = CircleShape,
                            ambientColor = accent.copy(alpha = 0.35f),
                            spotColor = accent.copy(alpha = 0.35f),
                        )
                        .clip(CircleShape)
                        .background(accent)
                        .clickable(enabled = enabled, onClick = onTogglePlay),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = if (isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                        contentDescription = if (isPlaying) {
                            stringResource(CommonR.string.player_audio_pause)
                        } else {
                            stringResource(CommonR.string.player_audio_play)
                        },
                        tint = Color.Black.copy(alpha = 0.85f),
                        modifier = Modifier.size(36.dp),
                    )
                }
                IconButton(
                    onClick = onSkipForward,
                    enabled = enabled,
                    modifier = Modifier.size(50.dp),
                ) {
                    SeekIntervalIcon(
                        forward = true,
                        seconds = skipForwardSeconds,
                        contentDescription = pluralStringResource(CommonR.plurals.player_skip_forward, skipForwardSeconds, skipForwardSeconds),
                        tint = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.size(32.dp),
                    )
                }
                if (hasChapters) {
                    IconButton(
                        onClick = onNextChapter,
                        enabled = enabled && hasNextChapter,
                        modifier = Modifier.size(48.dp),
                    ) {
                        Icon(
                            Icons.Filled.SkipNext,
                            contentDescription = stringResource(CommonR.string.audiobook_transport_nextChapter),
                            tint = MaterialTheme.colorScheme.onSurface.copy(alpha = if (hasNextChapter) 1f else 0.38f),
                            modifier = Modifier.size(24.dp),
                        )
                    }
                }
            }
        }
    }
}
