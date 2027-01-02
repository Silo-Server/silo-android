package org.siloserver.silo.android.ui.screens.player

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import org.siloserver.silo.common.R as CommonR

/** A button on [PlayerErrorView]. */
internal class PlayerErrorAction(val label: String, val onClick: () -> Unit)

/**
 * Playback failed: what happened, whatever may help ([actions], the likeliest
 * first), and always a way out. In a Watch Party that is the party panel
 * ([onOpenPartyPanel]), as for Back. Scrolls when a long message or large text
 * doesn't fit a phone held sideways.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PlayerErrorView(
    message: String,
    actions: List<PlayerErrorAction>,
    onGoBack: () -> Unit,
    onOpenPartyPanel: (() -> Unit)?,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(evenSafePadding()),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
            modifier = Modifier
                .verticalScroll(rememberScrollState())
                .padding(32.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.Warning,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error,
                modifier = Modifier.size(40.dp),
            )
            Text(
                text = message,
                color = Color.White,
                style = MaterialTheme.typography.bodyLarge,
                textAlign = TextAlign.Center,
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterHorizontally)) {
                val goBack = PlayerErrorAction(stringResource(CommonR.string.player_goBack), onOpenPartyPanel ?: onGoBack)
                (actions + goBack).forEachIndexed { index, action ->
                    if (index == 0) {
                        Button(onClick = action.onClick) { Text(action.label) }
                    } else {
                        OutlinedButton(onClick = action.onClick) { Text(action.label) }
                    }
                }
            }
        }
    }
}

/** The safe area with opposite sides made even, so a camera cutout can't push the message off center. */
@Composable
private fun evenSafePadding(): PaddingValues {
    val safe = WindowInsets.safeDrawing.asPaddingValues()
    val direction = LocalLayoutDirection.current
    return PaddingValues(
        horizontal = maxOf(safe.calculateLeftPadding(direction), safe.calculateRightPadding(direction)),
        vertical = maxOf(safe.calculateTopPadding(), safe.calculateBottomPadding()),
    )
}
