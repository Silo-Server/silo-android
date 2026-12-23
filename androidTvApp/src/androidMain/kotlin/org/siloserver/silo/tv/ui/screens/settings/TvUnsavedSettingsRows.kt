package org.siloserver.silo.tv.ui.screens.settings

import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.settings.SettingsPage
import org.siloserver.silo.common.settings.UnsavedSettings
import org.siloserver.silo.tv.ui.focus.claimFocusOrReport

/**
 * "Not Saved", above [page]'s list while the server doesn't have a change made
 * there. When the focused row goes, focus moves to the rows that are left, or
 * to the page's first setting ([firstSetting]).
 */
@Composable
internal fun TvUnsavedSettingsRows(
    page: SettingsPage,
    unsaved: UnsavedSettings,
    discardNeedsServer: Boolean,
    firstSetting: FocusRequester,
    onRetry: (SettingsPage) -> Unit,
    onDiscard: (SettingsPage) -> Unit,
    onDismissRefused: (SettingsPage) -> Unit,
) {
    val shown = unsaved.on(page)
    // Which rows show: held, refused.
    val rows by rememberUpdatedState(shown.held.isNotEmpty() to shown.refused.isNotEmpty())
    val visible = rows.first || rows.second
    var settledRows by remember { mutableStateOf(rows) }
    var hadFocus by remember { mutableStateOf(false) }
    var hasFocus by remember { mutableStateOf(false) }
    val remaining = remember { FocusRequester() }
    LaunchedEffect(rows) {
        if (hadFocus && !(visible && hasFocus)) {
            (if (visible) remaining else firstSetting).claimFocusOrReport(target = "unsaved_settings", action = "gone")
        }
        settledRows = rows
        hadFocus = visible && hasFocus
    }
    if (!visible) return

    // Nothing above the rows belongs to this page.
    val topRow = Modifier.focusProperties { up = FocusRequester.Cancel }

    Column(
        modifier = Modifier
            .padding(bottom = 10.dp)
            .onFocusChanged {
                hasFocus = it.hasFocus
                // Losing focus because a row went is not the viewer leaving the rows.
                if (rows == settledRows) hadFocus = it.hasFocus
            }
            .focusRequester(remaining)
            .focusGroup(),
    ) {
        SettingsGroup(title = stringResource(CommonR.string.settings_heldChange_header)) {
            if (shown.held.isNotEmpty()) {
                SettingsActionRow(
                    label = stringResource(CommonR.string.settings_heldChange_tryAgain),
                    onClick = { onRetry(page) },
                    modifier = topRow,
                )
                SettingsActionRow(
                    label = stringResource(CommonR.string.settings_heldChange_discard),
                    onClick = { onDiscard(page) },
                    destructive = true,
                )
                SettingsFooterText(
                    text = stringResource(
                        if (discardNeedsServer) {
                            CommonR.string.settings_heldChange_discardNeedsServer
                        } else {
                            CommonR.string.settings_heldChange_body
                        },
                    ),
                )
            }
            if (shown.refused.isNotEmpty()) {
                SettingsActionRow(
                    label = stringResource(CommonR.string.shell_notice_ok),
                    onClick = { onDismissRefused(page) },
                    modifier = if (shown.held.isEmpty()) topRow else Modifier,
                )
                SettingsFooterText(text = stringResource(page.refusedMessage))
            }
        }
    }
}
