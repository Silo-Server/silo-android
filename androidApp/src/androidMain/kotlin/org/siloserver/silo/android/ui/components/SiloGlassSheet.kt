package org.siloserver.silo.android.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import org.siloserver.silo.common.R as CommonR

/** A sheet of iOS's glass that floats off the edges, with Done and a centered [title]. The page behind shows through. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SiloGlassSheet(title: String, onDismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    val maxHeight = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.height.toDp() } * 0.88f
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        shape = RectangleShape,
        containerColor = Color.Transparent,
        contentColor = MaterialTheme.colorScheme.onSurface,
        dragHandle = null,
        contentWindowInsets = { WindowInsets(0) },
    ) {
        Box(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 8.dp).padding(bottom = 8.dp)) {
            SiloGlassCapsule(LocalGlassBackdrop.current?.content, Modifier.matchParentSize(), cornerRadius = SheetCornerRadius)
            Column(
                Modifier.fillMaxWidth().heightIn(max = maxHeight).clip(RoundedCornerShape(SheetCornerRadius))
                    .background(GlassPanelScrim),
            ) {
                Box(Modifier.fillMaxWidth().padding(16.dp)) {
                    Text(
                        title,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        textAlign = TextAlign.Center,
                        // Clear of Done, which grows with the text.
                        modifier = Modifier.align(Alignment.Center).padding(horizontal = 80.dp * LocalDensity.current.fontScale)
                            .semantics { heading() },
                    )
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = 0.12f))
                            .clickable(role = Role.Button, onClick = onDismiss)
                            .heightIn(min = 48.dp)
                            .padding(horizontal = 18.dp),
                    ) {
                        Text(stringResource(CommonR.string.common_done), style = MaterialTheme.typography.titleMedium)
                    }
                }
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp), content = content)
            }
        }
    }
}

private val SheetCornerRadius = 36.dp

/** Glass in a window of its own samples the page without the window's dim, so bright posters would wash out the text. */
internal val GlassPanelScrim = Color.Black.copy(alpha = 0.34f)
