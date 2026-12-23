package org.siloserver.silo.android.ui.screens.player

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import org.siloserver.silo.common.R as CommonR

/** Replaces the whole gesture surface, including all transport and skip actions. */
@Composable
internal fun PlayerTouchLock(onUnlock: () -> Unit) {
    val unlock = stringResource(CommonR.string.player_controls_unlockTouches)
    var prompt by remember { mutableStateOf(true) }
    val accessibility = LocalAccessibilityManager.current
    LaunchedEffect(prompt, accessibility) {
        if (prompt) {
            delay(
                accessibility?.calculateRecommendedTimeoutMillis(
                    originalTimeoutMillis = 4_000L,
                    containsIcons = true,
                    containsText = true,
                    containsControls = true,
                ) ?: 4_000L,
            )
            prompt = false
        }
    }
    BackHandler(onBack = onUnlock)
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
        if (prompt) {
            Box(Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { prompt = false } })
            PlayerActionPill(
                icon = Icons.Rounded.LockOpen,
                label = unlock,
                onClick = onUnlock,
                modifier = Modifier.windowInsetsPadding(WindowInsets.safeDrawing).padding(24.dp),
                dimmed = false,
            )
        } else {
            Box(
                Modifier
                    .fillMaxSize()
                    // An ordinary tap reveals the pill. An assistive action
                    // explicitly named Unlock must unlock even after timeout.
                    .clearAndSetSemantics {
                        role = Role.Button
                        contentDescription = unlock
                        onClick {
                            onUnlock()
                            true
                        }
                    }
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) { prompt = true },
            )
        }
    }
}
