package org.siloserver.silo.android.ui.screens.detail

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ThumbDown
import androidx.compose.material.icons.outlined.ThumbUp
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import org.siloserver.silo.android.ui.components.SiloDropdownMenuItem
import org.siloserver.silo.common.R as CommonR

/**
 * The title page's More menu entry for Not interested: Not Interested, or
 * Show in Recommendations once the title is marked.
 */
@Composable
internal fun DetailNotInterestedMenuItem(isNotInterested: Boolean, onClick: () -> Unit, dismiss: () -> Unit) {
    SiloDropdownMenuItem(
        text = {
            Text(
                stringResource(
                    if (isNotInterested) CommonR.string.cardMenu_showInRecommendations else CommonR.string.cardMenu_notInterested,
                ),
            )
        },
        leadingIcon = {
            Icon(if (isNotInterested) Icons.Outlined.ThumbUp else Icons.Outlined.ThumbDown, contentDescription = null)
        },
        onClick = {
            dismiss()
            onClick()
        },
    )
}
