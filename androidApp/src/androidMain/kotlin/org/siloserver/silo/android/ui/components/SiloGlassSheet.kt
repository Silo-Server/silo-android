package org.siloserver.silo.android.ui.components

import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.rememberScrollableState
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.collapse
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.expand
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import org.siloserver.silo.common.R as CommonR

/**
 * A sheet of iOS's glass that floats off the edges, with [leave] and a centered [title]. The page behind shows through.
 *
 * With [more], a phone opens the sheet at the end of [content], with the top of [more] showing, and pulling it up
 * shows the rest, as an iPhone sheet's half height does. A wider window has the room and shows both at once.
 *
 * @param canDismiss False while something it started must finish: swipes, taps outside and Back then do nothing.
 * @param leave The button at the start of the title row, Done unless another is given.
 * @param step Covers the screen in place of the sheet, for a step such as a PIN that handles Back itself.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SiloGlassSheet(
    title: String,
    onDismiss: () -> Unit,
    canDismiss: Boolean = true,
    leave: @Composable () -> Unit = { DoneButton(onDismiss) },
    step: (@Composable () -> Unit)? = null,
    more: (@Composable ColumnScope.() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val dismissible = canDismiss && step == null
    val window = LocalWindowInfo.current.containerSize
    val density = LocalDensity.current
    val pull = rememberSheetPull(enabled = more != null && with(density) { window.width.toDp() } < WideWindow)
    // Fades over the sheet, which stays below it, so neither coming nor going moves the sheet.
    val stepVisible = remember { MutableTransitionState(false) }
    stepVisible.targetState = step != null
    val stepShown = stepVisible.currentState || stepVisible.targetState
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        shape = RectangleShape,
        containerColor = Color.Transparent,
        contentColor = MaterialTheme.colorScheme.onSurface,
        dragHandle = null,
        contentWindowInsets = { WindowInsets(0) },
        sheetGesturesEnabled = dismissible,
        properties = ModalBottomSheetProperties(
            shouldDismissOnBackPress = dismissible,
            shouldDismissOnClickOutside = dismissible,
        ),
    ) {
        Box(if (stepShown) Modifier.fillMaxSize() else Modifier.fillMaxWidth(), contentAlignment = Alignment.BottomCenter) {
            Box(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 8.dp).padding(bottom = 8.dp)) {
                SiloGlassCapsule(LocalGlassBackdrop.current?.content, Modifier.matchParentSize(), cornerRadius = SheetCornerRadius)
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(SheetCornerRadius))
                        .background(GlassPanelScrim)
                        .pulledSheet(pull)
                        .heightIn(max = with(density) { window.height.toDp() } * 0.88f),
                ) {
                    // Dragging the title moves the sheet as dragging what is below it does.
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .onSizeChanged { pull.titleHeight = it.height }
                            .scrollable(rememberScrollableState { 0f }, Orientation.Vertical),
                    ) {
                        if (more != null) SheetHandle(pull, title)
                        Box(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = if (more != null) 0.dp else 16.dp, bottom = 16.dp)) {
                            Text(
                                title,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                textAlign = TextAlign.Center,
                                // Clear of Done, which grows with the text.
                                modifier = Modifier.align(Alignment.Center).padding(horizontal = 80.dp * density.fontScale)
                                    .semantics { heading() },
                            )
                            leave()
                        }
                    }
                    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 16.dp)) {
                        Column(
                            Modifier.fillMaxWidth().onSizeChanged { pull.restHeight = it.height }.padding(horizontal = 16.dp).padding(top = 16.dp),
                            content = content,
                        )
                        if (more != null) {
                            // The keyboard or a switch can reach a row that is still out of view.
                            Column(
                                Modifier.fillMaxWidth().padding(horizontal = 16.dp).onFocusChanged { if (it.hasFocus) pull.open() },
                                content = more,
                            )
                        }
                    }
                }
            }
            androidx.compose.animation.AnimatedVisibility(stepVisible, enter = fadeIn(tween(StepFadeMs)), exit = fadeOut(tween(StepFadeMs))) {
                // Keep the step while it fades out.
                var shown by remember { mutableStateOf(step) }
                step?.let { shown = it }
                Box(Modifier.fillMaxSize().background(Color.Black)) { shown?.invoke() }
            }
        }
    }
}

/** The short bar that says the sheet moves. A tap, or TalkBack's expand and collapse, moves it without a drag. */
@Composable
private fun ColumnScope.SheetHandle(pull: SheetPull, title: String) {
    Box(
        Modifier
            .align(Alignment.CenterHorizontally)
            .then(
                if (pull.enabled) {
                    Modifier
                        .clickable(interactionSource = null, indication = null, role = Role.Button, onClick = pull::toggle)
                        .semantics {
                            contentDescription = title
                            if (pull.isOpen) collapse { pull.toggle(); true } else expand { pull.toggle(); true }
                        }
                } else {
                    Modifier
                },
            )
            .padding(horizontal = 24.dp, vertical = 6.dp)
            .size(width = 56.dp, height = 4.dp)
            .background(Color.White.copy(alpha = 0.3f), CircleShape),
    )
}

@Composable
private fun DoneButton(onClick: () -> Unit) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .clip(CircleShape)
            .background(Color.White.copy(alpha = 0.12f))
            .clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = 48.dp)
            .padding(horizontal = 18.dp),
    ) {
        Text(stringResource(CommonR.string.common_done), style = MaterialTheme.typography.titleMedium)
    }
}

private val SheetCornerRadius = 36.dp

/** From here up, as on a tablet or an open foldable, the sheet shows all it has. */
private val WideWindow = 600.dp

private const val StepFadeMs = 180

/** Glass in a window of its own samples the page without the window's dim, so bright posters would wash out the text. */
internal val GlassPanelScrim = Color.Black.copy(alpha = 0.34f)
