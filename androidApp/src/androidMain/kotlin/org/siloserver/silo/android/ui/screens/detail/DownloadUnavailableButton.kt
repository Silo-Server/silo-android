package org.siloserver.silo.android.ui.screens.detail

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Download
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import org.siloserver.silo.android.ui.components.SiloDialog
import org.siloserver.silo.android.ui.components.SiloDialogAction
import org.siloserver.silo.android.ui.theme.SiloDetailActionControl
import org.siloserver.silo.common.R as CommonR

/**
 * The action row's Download control for an account the server does not let
 * download. It keeps Download's place, dimmed, and a tap says who can change
 * that, so the viewer is not left wondering where Download went.
 */
@Composable
internal fun DownloadUnavailableButton() {
    var showsReason by rememberSaveable { mutableStateOf(false) }
    val title = stringResource(CommonR.string.downloads_manager_unavailableTitle)
    Box(
        modifier = Modifier
            .size(42.dp)
            .alpha(DetailActionDisabledAlpha)
            .clip(CircleShape)
            .background(SiloDetailActionControl)
            // Not disabled, so the reason stays reachable with a screen reader.
            .clickable { showsReason = true }
            .semantics { stateDescription = title },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = Icons.Filled.Download,
            contentDescription = stringResource(CommonR.string.detail_download),
            tint = Color.White,
            modifier = Modifier.size(18.dp),
        )
    }
    if (showsReason) {
        SiloDialog(
            title = title,
            message = stringResource(CommonR.string.requests_error_permission),
            onDismissRequest = { showsReason = false },
            actions = listOf(
                SiloDialogAction(label = stringResource(CommonR.string.shell_notice_ok), onClick = { showsReason = false }),
            ),
        )
    }
}
