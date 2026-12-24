package org.siloserver.silo.android.ui.screens.settings

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.siloserver.silo.android.ui.components.SiloConfirmDialog
import org.siloserver.silo.android.ui.theme.SettingsDimens
import org.siloserver.silo.android.ui.theme.SiloDestructive
import org.siloserver.silo.android.ui.util.formatBytes
import org.siloserver.silo.common.R
import org.siloserver.silo.common.downloads.OtherDownloadData
import org.siloserver.silo.common.downloads.OtherDownloads
import org.siloserver.silo.common.i18n.currentFormatLocale

data class OtherDownloadDataState(
    val servers: List<OtherDownloadData> = emptyList(),
    /** Servers whose data is being removed right now. */
    val removing: Set<String> = emptySet(),
)

class OtherDownloadDataViewModel(private val otherDownloads: OtherDownloads) : ViewModel() {
    private val _state = MutableStateFlow(OtherDownloadDataState())
    val state: StateFlow<OtherDownloadDataState> = _state.asStateFlow()

    fun refresh() {
        viewModelScope.launch { reload() }
    }

    fun remove(serverId: String) {
        if (serverId in _state.value.removing) return
        val asker = otherDownloads.asker() ?: return
        _state.update { it.copy(removing = it.removing + serverId) }
        viewModelScope.launch {
            try {
                otherDownloads.remove(serverId, asker)
                reload()
            } finally {
                _state.update { it.copy(removing = it.removing - serverId) }
            }
        }
    }

    private suspend fun reload() {
        val servers = otherDownloads.list()
        _state.update { it.copy(servers = servers) }
    }
}

/** Downloads the open profile can't see, one row per server, each with its own Remove. */
@Composable
internal fun OtherDownloadDataSection(state: OtherDownloadDataState, onRemove: (serverId: String) -> Unit) {
    var askingFor by rememberSaveable { mutableStateOf<String?>(null) }
    SettingsSection(
        title = stringResource(R.string.downloads_settings_otherData),
        footer = stringResource(R.string.downloads_settings_otherDataFooter),
    ) {
        state.servers.forEachIndexed { index, server ->
            val remove = stringResource(R.string.downloads_settings_remove)
            SettingsRow(
                label = server.serverName,
                description = stringResource(
                    if (server.isOpenServer) R.string.downloads_settings_otherProfiles else R.string.downloads_settings_otherServer,
                ),
                value = formatBytes(server.bytes, currentFormatLocale()),
                showDivider = index > 0,
            ) {
                Spacer(Modifier.width(SettingsDimens.rowTrailingGap))
                TextButton(
                    onClick = { askingFor = server.serverId },
                    enabled = server.serverId !in state.removing,
                    modifier = Modifier.semantics { contentDescription = "$remove ${server.serverName}" },
                ) {
                    Text(remove, color = SiloDestructive)
                }
            }
        }
    }
    state.servers.firstOrNull { it.serverId == askingFor }?.let { server ->
        SiloConfirmDialog(
            title = stringResource(R.string.downloads_settings_removeOtherTitle, server.serverName),
            body = stringResource(
                if (server.isOpenServer) {
                    R.string.downloads_settings_removeOtherProfilesMessage
                } else {
                    R.string.downloads_settings_removeOtherServerMessage
                },
            ),
            confirmLabel = stringResource(R.string.downloads_settings_remove),
            onConfirm = {
                askingFor = null
                onRemove(server.serverId)
            },
            onDismiss = { askingFor = null },
        )
    }
}
