package org.siloserver.silo.android.ui.components

import org.siloserver.silo.common.R as CommonR
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import org.siloserver.silo.android.ui.theme.SiloDestructive
import org.siloserver.silo.android.ui.theme.SiloAccent
import org.siloserver.silo.android.ui.theme.SiloForeground
import org.siloserver.silo.android.ui.theme.SiloSurfaceContainerHigh

/**
 * How a dialog button reads: the safe default, the one recommended action, a
 * destructive one, or a destructive one that stays quiet (red text on the
 * default fill) so a safe [Primary] beside it reads as the default.
 */
enum class SiloDialogActionStyle { Default, Primary, Destructive, DestructiveQuiet }

data class SiloDialogAction(
    val label: String,
    val onClick: () -> Unit,
    val style: SiloDialogActionStyle = SiloDialogActionStyle.Default,
    val enabled: Boolean = true,
    /** Takes focus when the dialog opens, for a keyboard or D-pad (touch never shows it). */
    val focusedByDefault: Boolean = false,
)

internal object SiloDialogColors {
    val Surface = SiloSurfaceContainerHigh
    val DefaultButton = Color.White.copy(alpha = 0.08f)
}

/**
 * Confirmations center the prompt over the actions. Forms keep the heading
 * aligned with the fields. The whole card can scroll on a short display.
 *
 * With [glass] the card is the glass of menus and sheets, over [LocalGlassBackdrop].
 */
@Composable
fun SiloDialog(
    title: String,
    onDismissRequest: () -> Unit,
    actions: List<SiloDialogAction>,
    modifier: Modifier = Modifier,
    message: String? = null,
    icon: ImageVector? = null,
    iconTint: Color = SiloForeground,
    glass: Boolean = false,
    /** The tap to open beside, in window pixels. Null centers the card. */
    press: IntOffset? = rememberMenuPress(),
    content: (@Composable ColumnScope.() -> Unit)? = null,
) {
    val confirmation = content == null
    SiloDialogWindow(
        onDismissRequest = onDismissRequest,
        compact = true,
        press = press,
        verticalMargin = 24.dp,
    ) {
        val shape = RoundedCornerShape(DialogCornerRadius)
        val colors = MaterialTheme.colorScheme
        val alignment = if (confirmation) Alignment.CenterHorizontally else Alignment.Start
        val textAlignment = if (confirmation) TextAlign.Center else TextAlign.Start
        val tint = when (iconTint) {
            SiloDestructive -> SiloAccent.Red
            SiloForeground -> SiloAccent.Blue
            else -> iconTint
        }
        val initialFocus = remember { FocusRequester() }
        Box(modifier.widthIn(max = 420.dp).fillMaxWidth()) {
            if (glass) {
                SiloGlassCapsule(LocalGlassBackdrop.current?.content, Modifier.matchParentSize(), cornerRadius = DialogCornerRadius)
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(shape)
                    .then(
                        if (glass) {
                            Modifier.background(GlassPanelScrim)
                        } else {
                            Modifier.background(colors.surfaceContainerHigh).border(1.dp, colors.outlineVariant, shape)
                        },
                    )
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 22.dp, vertical = 24.dp),
                horizontalAlignment = alignment,
            ) {
                if (icon != null) {
                    Box(
                        modifier = Modifier
                            .padding(bottom = 16.dp)
                            .size(52.dp)
                            .clip(CircleShape)
                            .background(tint.copy(alpha = 0.14f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(imageVector = icon, contentDescription = null, tint = tint, modifier = Modifier.size(26.dp))
                    }
                }
                Text(
                    text = title,
                    color = colors.onSurface,
                    textAlign = textAlignment,
                    style = MaterialTheme.typography.headlineLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                if (!message.isNullOrBlank()) {
                    Text(
                        text = message,
                        color = colors.onSurface.copy(alpha = 0.76f),
                        textAlign = textAlignment,
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier.padding(top = 10.dp),
                    )
                }
                if (content != null) {
                    CompositionLocalProvider(
                        LocalContentColor provides colors.onSurface.copy(alpha = 0.76f),
                        LocalTextStyle provides MaterialTheme.typography.bodyLarge,
                    ) {
                        Column(
                            modifier = Modifier.padding(top = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                            content = content,
                        )
                    }
                }
                if (actions.isNotEmpty()) {
                    Column(
                        modifier = Modifier.padding(top = 22.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        actions.forEach { action ->
                            SiloDialogButton(action, if (action.focusedByDefault) initialFocus else null)
                        }
                        if (actions.any { it.focusedByDefault && it.enabled }) {
                            LaunchedEffect(Unit) { runCatching { initialFocus.requestFocus() } }
                        }
                    }
                }
            }
        }
    }
}

private val DialogCornerRadius = 28.dp

@Composable
private fun SiloDialogButton(action: SiloDialogAction, focusRequester: FocusRequester?) {
    val colors = MaterialTheme.colorScheme
    val (fill, textColor) = when (action.style) {
        SiloDialogActionStyle.Primary -> SiloAccent.Blue to colors.onPrimary
        SiloDialogActionStyle.Destructive -> SiloAccent.Red to Color(0xFF530C0C)
        SiloDialogActionStyle.DestructiveQuiet -> SiloAccent.Red.copy(alpha = 0.1f) to SiloAccent.Red
        SiloDialogActionStyle.Default -> SiloDialogColors.DefaultButton to colors.onSurface
    }
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    Button(
        onClick = action.onClick,
        enabled = action.enabled,
        interactionSource = interaction,
        shape = RoundedCornerShape(16.dp),
        colors = ButtonDefaults.buttonColors(containerColor = fill, contentColor = textColor),
        border = if (focused) BorderStroke(2.dp, colors.onSurface) else null,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 50.dp)
            .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Text(
            text = action.label,
            style = MaterialTheme.typography.titleMedium,
            textAlign = TextAlign.Center,
        )
    }
}

/**
 * The one confirmation dialog: a question, what it does, and two buttons.
 *
 * Cancel is the safe choice and sits last, under the action. The action is
 * tinted red when it destroys or discards something.
 */
@Composable
fun SiloConfirmDialog(
    title: String,
    body: String?,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    dismissLabel: String = stringResource(CommonR.string.common_cancel),
    destructive: Boolean = true,
    confirmEnabled: Boolean = true,
    icon: ImageVector? = null,
) {
    SiloDialog(
        title = title,
        message = body,
        onDismissRequest = onDismiss,
        modifier = modifier,
        icon = icon,
        iconTint = if (destructive) SiloDestructive else SiloForeground,
        actions = listOf(
            SiloDialogAction(
                label = confirmLabel,
                onClick = onConfirm,
                style = if (destructive) SiloDialogActionStyle.Destructive else SiloDialogActionStyle.Primary,
                enabled = confirmEnabled,
            ),
            SiloDialogAction(label = dismissLabel, onClick = onDismiss),
        ),
    )
}

