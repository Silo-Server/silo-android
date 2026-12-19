package org.siloserver.silo.tv.ui.components

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Edit
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.siloserver.silo.common.R.string as S
import org.siloserver.silo.common.i18n.localizedResources
import org.siloserver.silo.common.ui.issues.*
import org.siloserver.silo.issues.validIssueText
import org.siloserver.silo.model.catalog.FileVersion
import org.siloserver.silo.tv.ui.focus.tvModalFocusBoundary
import org.siloserver.silo.tv.ui.screens.detail.TvPlaybackFormatting
import org.siloserver.silo.tv.ui.screens.detail.rememberTvPlaybackText

@Composable
internal fun TvIssues() = TvControls.Panel(Modifier.tvDialogSurface().tvModalFocusBoundary(), remote = true)

private object TvControls : IssueControls {
    @Composable
    override fun Action(text: String, enabled: Boolean, destructive: Boolean, click: () -> Unit) =
        TvDialogButton(text, click, enabled = enabled)

    @Composable
    override fun Categories(label: String, labels: List<String>, selected: Int, enabled: Boolean, choose: (Int) -> Unit) {
        IssueCopy(label)
        labels.indices.chunked(2).forEach { pair ->
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                for (index in pair) {
                    TvOptionDialogRow(
                        title = labels[index], subtitle = null, selected = selected == index, enabled = enabled,
                        icon = null, onClick = { choose(index) }, modifier = Modifier.weight(1f),
                        filled = true,
                    )
                }
                if (pair.size == 1) Spacer(Modifier.weight(1f))
            }
        }
    }

    @Composable
    override fun Pick(label: String, labels: List<String>, selected: Int, enabled: Boolean, choose: (Int) -> Unit) {
        var show by remember { mutableStateOf(false) }
        val value = labels.getOrNull(selected) ?: localizedResources().getString(S.detail_picker_select)
        TvOptionDialogRow(
            title = "$label · $value", subtitle = null, selected = false, enabled = enabled,
            icon = Icons.AutoMirrored.Filled.KeyboardArrowRight, onClick = { show = true }, filled = true,
        )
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
        TvOptionDialogRow(
            title = label, subtitle = value, subtitleMaxLines = 2, selected = false, enabled = enabled,
            icon = Icons.Filled.Edit, onClick = { show = true }, filled = true,
        )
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
