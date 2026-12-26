package org.siloserver.silo.android.iptv

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import org.siloserver.silo.iptv.IptvAccountType
import org.siloserver.silo.iptv.IptvBufferSize
import org.siloserver.silo.iptv.IptvChannel
import org.siloserver.silo.iptv.IptvGuideTimeline
import org.siloserver.silo.iptv.IptvProgram
import org.siloserver.silo.iptv.IptvStreamFormat
import org.siloserver.silo.iptv.repository.IptvSearchResult
import org.siloserver.silo.iptv.store.IptvSettings
import org.siloserver.silo.iptv.ui.IptvDesignTokens
import org.siloserver.silo.iptv.viewmodel.IptvGuideUiState
import org.siloserver.silo.iptv.viewmodel.IptvGuideViewModel

@Composable
fun IptvPhoneSettingsScreen(
    state: IptvGuideUiState,
    viewModel: IptvGuideViewModel,
    bottomPadding: Dp,
    onBack: () -> Unit,
) {
    BackHandler(onBack = onBack)
    val scope = rememberCoroutineScope()
    val settingsStore = viewModel.repository.settingsStore
    var addFormMode by remember { mutableStateOf<IptvAccountType?>(null) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(IptvDesignTokens.BackgroundBrush)
            .statusBarsPadding(),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { if (addFormMode != null) addFormMode = null else onBack() }) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back", tint = Color.White)
            }
            Text("Live TV Settings", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
        }

        LazyColumn(
            modifier = Modifier.fillMaxWidth().weight(1f),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = bottomPadding + 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (addFormMode != null) {
                item {
                    PhoneAddAccountForm(
                        mode = addFormMode!!,
                        viewModel = viewModel,
                        onDone = { addFormMode = null },
                    )
                }
            } else {
                item {
                    PhoneSectionHeader("ACCOUNTS")
                }
                items(state.accounts, key = { it.id }) { acc ->
                    val isSyncing = acc.id in state.syncStatus.syncingAccountIds
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(IptvDesignTokens.Surface1)
                            .border(0.5.dp, IptvDesignTokens.BorderSubtle, RoundedCornerShape(14.dp))
                            .padding(14.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(acc.name, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                                Text(
                                    text = listOfNotNull(acc.serverUrl, acc.username).joinToString(" · "),
                                    color = IptvDesignTokens.TextTertiary,
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                )
                            }
                            Text(
                                text = if (isSyncing) "SYNCING" else (acc.status ?: "ACTIVE").uppercase(),
                                color = IptvDesignTokens.ActiveBadgeGreen,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                        if (!acc.lastError.isNullOrBlank()) {
                            Spacer(Modifier.height(6.dp))
                            Text(acc.lastError!!, color = IptvDesignTokens.DestructiveRed, fontSize = 12.sp)
                        }
                        Spacer(Modifier.height(10.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { viewModel.refreshAccountNow(acc.id) }) {
                                Text("Refresh Now", color = Color.White)
                            }
                            OutlinedButton(onClick = { viewModel.removeAccount(acc.id) }) {
                                Text("Remove", color = IptvDesignTokens.DestructiveRed)
                            }
                        }
                    }
                }
                item {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                        Button(
                            onClick = { addFormMode = IptvAccountType.XTREAM },
                            colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = IptvDesignTokens.FocusFg),
                            modifier = Modifier.weight(1f),
                        ) { Text("+ Xtream") }
                        OutlinedButton(
                            onClick = { addFormMode = IptvAccountType.M3U },
                            modifier = Modifier.weight(1f),
                        ) { Text("+ M3U URL", color = Color.White) }
                    }
                }

                item {
                    PhoneSectionHeader("TV GUIDE & SYNC")
                    PhoneSettingsCard {
                        PhoneToggleItem(
                            title = "Sync channels on launch",
                            checked = state.settings.syncOnLaunch,
                            onChange = { scope.launch { settingsStore.setSyncOnLaunch(it) } },
                        )
                        PhoneClickItem(
                            title = "EPG refresh interval",
                            value = "Every ${state.settings.epgRefreshHours}h",
                            onClick = {
                                val list = IptvSettings.EPG_REFRESH_CHOICES
                                val next = list[(list.indexOf(state.settings.epgRefreshHours) + 1) % list.size]
                                scope.launch { settingsStore.setEpgRefreshHours(next) }
                            },
                        )
                        PhoneToggleItem(
                            title = "Fill in missing guide on focus",
                            checked = state.settings.fillMissingGuide,
                            onChange = { scope.launch { settingsStore.setFillMissingGuide(it) } },
                        )
                        PhoneClickItem(
                            title = "Requests in last 24h",
                            value = state.requestsLast24h.toString(),
                            onClick = {},
                        )
                    }
                }

                item {
                    PhoneSectionHeader("PLAYBACK")
                    PhoneSettingsCard {
                        PhoneClickItem(
                            title = "Stream format",
                            value = state.settings.streamFormat.displayLabel,
                            onClick = {
                                val next = if (state.settings.streamFormat == IptvStreamFormat.MPEG_TS) IptvStreamFormat.HLS else IptvStreamFormat.MPEG_TS
                                scope.launch { settingsStore.setStreamFormat(next) }
                            },
                        )
                        PhoneClickItem(
                            title = "Buffer size",
                            value = state.settings.bufferSize.label,
                            onClick = {
                                val all = IptvBufferSize.entries
                                val next = all[(all.indexOf(state.settings.bufferSize) + 1) % all.size]
                                scope.launch { settingsStore.setBufferSize(next) }
                            },
                        )
                        PhoneToggleItem(
                            title = "Auto-reconnect on drop",
                            checked = state.settings.autoReconnect,
                            onChange = { scope.launch { settingsStore.setAutoReconnect(it) } },
                        )
                        PhoneToggleItem(
                            title = "Show Playback Stats HUD by default",
                            checked = state.settings.showStatsHudByDefault,
                            onChange = { scope.launch { settingsStore.setShowStatsHudByDefault(it) } },
                        )
                        PhoneToggleItem(
                            title = "Show channel logos",
                            checked = state.settings.showChannelLogos,
                            onChange = { scope.launch { settingsStore.setShowChannelLogos(it) } },
                        )
                    }
                }

                item {
                    PhoneSectionHeader("PARENTAL CONTROLS")
                    PhoneSettingsCard {
                        PhoneToggleItem(
                            title = "Lock adult groups",
                            checked = state.settings.lockAdultGroups,
                            onChange = { scope.launch { settingsStore.setLockAdultGroups(it) } },
                        )
                        PhoneToggleItem(
                            title = "Hide locked channels in guide",
                            checked = state.settings.hideLockedChannelsInGuide,
                            onChange = { scope.launch { settingsStore.setHideLockedChannelsInGuide(it) } },
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun IptvPhoneOnboardingScreen(
    viewModel: IptvGuideViewModel,
    bottomPadding: Dp,
) {
    var mode by remember { mutableStateOf(IptvAccountType.XTREAM) }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(IptvDesignTokens.BackgroundBrush)
            .statusBarsPadding(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 20.dp, bottom = bottomPadding + 24.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item {
            Text("Set up Live TV", color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(4.dp))
            Text(
                "Add an Xtream Codes login or M3U/XMLTV playlist. Movies & Series remain on Silo Server.",
                color = IptvDesignTokens.TextSecondary,
                fontSize = 13.sp,
            )
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(if (mode == IptvAccountType.XTREAM) Color.White else IptvDesignTokens.Surface1)
                        .clickable { mode = IptvAccountType.XTREAM }
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                ) {
                    Text(
                        "Xtream Codes",
                        color = if (mode == IptvAccountType.XTREAM) IptvDesignTokens.FocusFg else Color.White,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 13.sp,
                    )
                }
                Box(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(if (mode == IptvAccountType.M3U) Color.White else IptvDesignTokens.Surface1)
                        .clickable { mode = IptvAccountType.M3U }
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                ) {
                    Text(
                        "M3U Playlist",
                        color = if (mode == IptvAccountType.M3U) IptvDesignTokens.FocusFg else Color.White,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 13.sp,
                    )
                }
            }
        }
        item {
            PhoneAddAccountForm(mode = mode, viewModel = viewModel, onDone = {})
        }
    }
}

@Composable
fun IptvPhoneSearchScreen(
    query: String,
    result: IptvSearchResult,
    bottomPadding: Dp,
    onQueryChange: (String) -> Unit,
    onWatchChannel: (IptvChannel) -> Unit,
    onOpenProgram: (IptvChannel, IptvProgram) -> Unit,
    onBack: () -> Unit,
) {
    BackHandler(onBack = onBack)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(IptvDesignTokens.BackgroundBrush)
            .statusBarsPadding()
            .padding(horizontal = 16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 8.dp)) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back", tint = Color.White)
            }
            OutlinedTextField(
                value = query,
                onValueChange = onQueryChange,
                placeholder = { Text("Search channels or programmes", color = IptvDesignTokens.TextTertiary) },
                singleLine = true,
                colors = phoneTextFieldColors(),
                modifier = Modifier.weight(1f),
            )
        }

        LazyColumn(
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(bottom = bottomPadding + 20.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (result.channels.isNotEmpty()) {
                item { PhoneSectionHeader("CHANNELS") }
                items(result.channels, key = { "sc_${it.accountId}|${it.channelKey}" }) { ch ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(IptvDesignTokens.Surface1)
                            .clickable { onWatchChannel(ch) }
                            .padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("${ch.number}", color = IptvDesignTokens.TextTertiary, fontSize = 12.sp, modifier = Modifier.width(36.dp))
                        Text(ch.name, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
            if (result.programs.isNotEmpty()) {
                item { PhoneSectionHeader("PROGRAMMES") }
                items(result.programs, key = { (c, p) -> "sp_${c.channelKey}_${p.startUtcMs}" }) { (ch, prog) ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(IptvDesignTokens.Surface1)
                            .clickable { onOpenProgram(ch, prog) }
                            .padding(12.dp),
                    ) {
                        Text(prog.title, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                        Text(
                            "${ch.name} · ${IptvGuideTimeline.formatClockHm(prog.startUtcMs)} – ${IptvGuideTimeline.formatClockHm(prog.endUtcMs)}",
                            color = IptvDesignTokens.TextTertiary,
                            fontSize = 12.sp,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PhoneAddAccountForm(
    mode: IptvAccountType,
    viewModel: IptvGuideViewModel,
    onDone: () -> Unit,
) {
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var epgUrl by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    PhoneSettingsCard {
        OutlinedTextField(
            value = name,
            onValueChange = { name = it },
            label = { Text("Provider Name (optional)") },
            singleLine = true,
            colors = phoneTextFieldColors(),
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = url,
            onValueChange = { url = it },
            label = { Text(if (mode == IptvAccountType.XTREAM) "Server URL (http://host:port)" else "M3U / M3U8 URL") },
            singleLine = true,
            colors = phoneTextFieldColors(),
            modifier = Modifier.fillMaxWidth(),
        )
        if (mode == IptvAccountType.XTREAM) {
            OutlinedTextField(
                value = username,
                onValueChange = { username = it },
                label = { Text("Username") },
                singleLine = true,
                colors = phoneTextFieldColors(),
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = password,
                onValueChange = { password = it },
                label = { Text("Password") },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                colors = phoneTextFieldColors(),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        OutlinedTextField(
            value = epgUrl,
            onValueChange = { epgUrl = it },
            label = { Text("Custom XMLTV URL (optional)") },
            singleLine = true,
            colors = phoneTextFieldColors(),
            modifier = Modifier.fillMaxWidth(),
        )
        if (!error.isNullOrBlank()) {
            Text(error!!, color = IptvDesignTokens.DestructiveRed, fontSize = 12.sp)
        }
        Spacer(Modifier.height(6.dp))
        Button(
            enabled = !busy,
            colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = IptvDesignTokens.FocusFg),
            modifier = Modifier.fillMaxWidth(),
            onClick = {
                busy = true
                error = null
                if (mode == IptvAccountType.XTREAM) {
                    viewModel.addXtreamAccount(name, url, username, password, epgUrl.takeIf { it.isNotBlank() }) { res ->
                        busy = false
                        error = res.exceptionOrNull()?.message
                        if (res.isSuccess) onDone()
                    }
                } else {
                    viewModel.addM3uAccount(name, url, epgUrl.takeIf { it.isNotBlank() }) { res ->
                        busy = false
                        error = res.exceptionOrNull()?.message
                        if (res.isSuccess) onDone()
                    }
                }
            },
        ) {
            Text(if (busy) "Connecting & Syncing…" else "Connect & Sync", fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun PhoneSectionHeader(title: String) {
    Text(
        text = title,
        color = IptvDesignTokens.TextTertiary,
        fontSize = 11.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = 1.2.sp,
        modifier = Modifier.padding(top = 6.dp, bottom = 4.dp),
    )
}

@Composable
private fun PhoneSettingsCard(content: @Composable () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(IptvDesignTokens.Surface1)
            .border(0.5.dp, IptvDesignTokens.BorderSubtle, RoundedCornerShape(14.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        content()
    }
}

@Composable
private fun PhoneToggleItem(title: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().clickable { onChange(!checked) },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, color = Color.White, fontSize = 14.sp, modifier = Modifier.weight(1f))
        Switch(
            checked = checked,
            onCheckedChange = onChange,
            colors = SwitchDefaults.colors(checkedTrackColor = IptvDesignTokens.SuccessGreen),
        )
    }
}

@Composable
private fun PhoneClickItem(title: String, value: String, onClick: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, color = Color.White, fontSize = 14.sp, modifier = Modifier.weight(1f))
        Text(value, color = IptvDesignTokens.TextSecondary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun phoneTextFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedTextColor = Color.White,
    unfocusedTextColor = Color.White,
    focusedBorderColor = Color.White,
    unfocusedBorderColor = IptvDesignTokens.BorderSubtle,
    focusedLabelColor = Color.White,
    unfocusedLabelColor = IptvDesignTokens.TextTertiary,
    cursorColor = Color.White,
)
