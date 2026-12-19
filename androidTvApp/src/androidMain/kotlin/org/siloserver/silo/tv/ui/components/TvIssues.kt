package org.siloserver.silo.tv.ui.components

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.tv.material3.Text
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import org.siloserver.silo.common.R.string as S
import org.siloserver.silo.common.i18n.localizedResources
import org.siloserver.silo.common.ui.issues.*
import org.siloserver.silo.issues.validIssueText
import org.siloserver.silo.model.catalog.FileVersion
import org.siloserver.silo.tv.ui.focus.tvModalFocusBoundary
import org.siloserver.silo.tv.ui.screens.detail.TvPlaybackFormatting
import org.siloserver.silo.tv.ui.screens.detail.rememberTvPlaybackText
import org.siloserver.silo.tv.ui.screens.settings.SettingsValueRow

@Composable
internal fun TvIssues() = TvControls.Panel(Modifier.tvDialogSurface().tvModalFocusBoundary(), remote = true)

private object TvControls : IssueControls {
    @Composable
    override fun Action(text: String, enabled: Boolean, destructive: Boolean, click: () -> Unit) =
        TvDialogButton(text, click, Modifier.fillMaxWidth(), enabled = enabled)

    @Composable
    override fun Pick(label: String, labels: List<String>, selected: Int, enabled: Boolean, choose: (Int) -> Unit) {
        var show by remember { mutableStateOf(false) }
        SettingsValueRow(label, labels.getOrNull(selected) ?: localizedResources().getString(S.detail_picker_select),
            { show = true }, enabled = enabled)
        if (show) TvOptionDialog(label, labels.mapIndexed { index, option ->
            TvDialogOption(index.toString(), option, selected = selected == index) {
                show = false
                choose(index)
            }
        }, onDismiss = { show = false })
    }

    @Composable
    override fun Editor(label: String, hint: String?, value: String, enabled: Boolean, change: (String) -> Unit) {
        var show by remember { mutableStateOf(false) }
        SettingsValueRow(label, "", { show = true }, enabled = enabled)
        if (value.isNotBlank()) Text(value, color = Color.White, fontSize = 15.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
        if (show) TvTextInputDialog(
            title = label, label = label, confirmLabel = localizedResources().getString(S.common_done),
            onConfirm = { change(it); show = false }, onDismiss = { show = false },
            initialValue = value, allowBlank = true, multiline = true,
            validation = { if (validIssueText(it)) null else issueTextError(it) },
        )
    }

    @Composable
    override fun versions(files: List<FileVersion>): List<String> {
        val text = rememberTvPlaybackText()
        return TvPlaybackFormatting.versionPickerLabels(files, text).mapIndexed { index, label ->
            label.takeUnless { TvPlaybackFormatting.versionShortLabel(files[index], text) == text.auto }.orEmpty()
        }
    }
}
