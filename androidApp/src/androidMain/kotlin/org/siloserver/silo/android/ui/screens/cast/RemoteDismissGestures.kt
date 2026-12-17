package org.siloserver.silo.android.ui.screens.cast

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.IntSize
import org.siloserver.silo.android.ui.components.dismissGestures

@Composable
internal fun Modifier.remoteDismissGestures(width: Int, height: Int, onMinimize: () -> Unit): Modifier =
    dismissGestures(IntSize(width, height), onDismiss = { onMinimize(); true })
