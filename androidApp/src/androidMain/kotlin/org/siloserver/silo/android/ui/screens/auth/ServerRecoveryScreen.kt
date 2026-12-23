package org.siloserver.silo.android.ui.screens.auth

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinViewModel
import org.koin.core.parameter.parametersOf
import org.siloserver.silo.android.ui.components.SiloConfirmDialog
import org.siloserver.silo.android.ui.components.downloadsSentence
import org.siloserver.silo.android.ui.components.marquee.MarqueeButton
import org.siloserver.silo.android.ui.components.marquee.MarqueeButtonKind
import org.siloserver.silo.android.ui.components.marquee.MarqueeErrorText
import org.siloserver.silo.android.ui.components.marquee.MarqueeHeadline
import org.siloserver.silo.android.ui.components.marquee.MarqueeStage
import org.siloserver.silo.android.ui.components.marquee.MarqueeWordmark
import org.siloserver.silo.android.ui.screens.servers.ServerListViewModel
import org.siloserver.silo.android.ui.screens.servers.ServerSwitchDestination
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.stringResourceWithNames
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.common.recovery.ServerRecoveryViewModel
import org.siloserver.silo.common.recovery.badge
import org.siloserver.silo.common.recovery.lead
import org.siloserver.silo.common.recovery.title
import org.siloserver.silo.common.ui.marquee.MarqueeColors
import org.siloserver.silo.common.ui.marquee.MarqueeScrimStyle
import org.siloserver.silo.common.ui.marquee.MarqueeServerMark
import org.siloserver.silo.common.ui.marquee.ServerBranding
import org.siloserver.silo.common.ui.marquee.ServerBrandingCache
import org.siloserver.silo.repository.SavedServerCheck

/**
 * The saved server answers but can't be used (silo-apple
 * `RestoredServerRecoveryView`): why, Try again, Manage servers and Forget
 * this server. Nothing saved changes until Forget is confirmed.
 *
 * @param problem What is wrong, and with which server. The page is about that one only.
 * @param opensOffline Whether a launch would open now without the server, on this profile's downloads.
 * @param onContinue The page has nothing more to say: open what a launch would now.
 * @param onChangeAccount Null while no other account can be opened.
 * @param onForgotten Where the app goes once the server is forgotten.
 */
@Composable
fun ServerRecoveryScreen(
    problem: SavedServerCheck.Recovery,
    opensOffline: suspend () -> Boolean,
    onContinue: () -> Unit,
    onManageServers: () -> Unit,
    onChangeAccount: (() -> Unit)?,
    onForgotten: (ServerSwitchDestination) -> Unit,
    viewModel: ServerRecoveryViewModel = koinViewModel(parameters = { parametersOf(problem) }),
    servers: ServerListViewModel = koinViewModel(),
    brandingCache: ServerBrandingCache = koinInject(),
) {
    val state by viewModel.uiState.collectAsState()
    val serverState by servers.uiState.collectAsState()
    val server = state.server
    var confirmsForget by rememberSaveable { mutableStateOf(false) }
    val busy = state.isBusy || serverState.isWorking

    LaunchedEffect(state.isDone) { if (state.isDone) onContinue() }
    LaunchedEffect(serverState.switchedTo) {
        val destination = serverState.switchedTo ?: return@LaunchedEffect
        servers.onSwitchConsumed()
        onForgotten(destination)
    }

    val name = server?.displayName ?: stringResource(CommonR.string.setup_recovery_serverFallback)
    if (confirmsForget && server != null && !state.isDone) {
        val counting = serverState.isCountingDownloads(server.id)
        SiloConfirmDialog(
            title = stringResource(CommonR.string.setup_recovery_forgetTitle),
            body = listOfNotNull(
                stringResourceWithNames(CommonR.string.setup_recovery_forgetBody, name),
                when {
                    counting -> null
                    serverState.hasUnreadDownloads(server.id) -> stringResource(CommonR.string.profiles_delete_downloads)
                    else -> downloadsSentence(CommonR.string.accounts_remove_downloads, serverState.downloadsOn(server.id))
                },
            ).joinToString(" "),
            confirmLabel = stringResource(CommonR.string.setup_recovery_forgetConfirm),
            // Not before the question can say that downloads go too.
            confirmEnabled = !counting,
            onConfirm = {
                confirmsForget = false
                viewModel.forget(servers::onRemove)
            },
            onDismiss = { confirmsForget = false },
        )
    }

    MarqueeStage(scrim = MarqueeScrimStyle.Bottom, frostStart = 0.45f, topBar = { MarqueeWordmark() }) {
        ServerStatusCard(
            name = name,
            address = server?.let { ServerBranding.hostLabel(it.url) }.orEmpty(),
            markUrl = server?.let { brandingCache.branding(it.url)?.markUrl },
            status = stringResource(state.reason.badge),
        )
        MarqueeHeadline(
            title = stringResource(state.reason.title),
            lead = state.reason.lead.text(),
            modifier = Modifier.padding(top = 26.dp),
        )
        val error = state.message?.text()
            ?: stringResource(CommonR.string.setup_recovery_error_forgetFailed).takeIf { serverState.removeFailedServerId != null }
        error?.let {
            MarqueeErrorText(it, Modifier.padding(top = 14.dp).semantics { liveRegion = LiveRegionMode.Polite })
        }
        Column(Modifier.padding(top = 26.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            MarqueeButton(
                text = stringResource(if (state.isBusy) CommonR.string.notReady_checking else CommonR.string.common_tryAgain),
                onClick = {
                    servers.onRemoveFailureConsumed()
                    viewModel.retry(opensOffline)
                },
                isLoading = state.isBusy,
                enabled = !busy,
            )
            MarqueeButton(
                text = stringResource(CommonR.string.setup_recovery_manageServers),
                onClick = onManageServers,
                kind = MarqueeButtonKind.Glass,
                enabled = !busy,
            )
            onChangeAccount?.let {
                MarqueeButton(
                    text = stringResource(CommonR.string.changeAccount_title),
                    onClick = it,
                    kind = MarqueeButtonKind.Glass,
                    enabled = !busy,
                )
            }
            MarqueeButton(
                text = stringResource(CommonR.string.setup_recovery_forget),
                onClick = { confirmsForget = true },
                kind = MarqueeButtonKind.Plain,
                isLoading = serverState.isWorking,
                enabled = !busy && server != null,
            )
        }
    }
}

/** Which server this is about, with what is wrong as its badge. */
@Composable
private fun ServerStatusCard(name: String, address: String, markUrl: String?, status: String) {
    val shape = RoundedCornerShape(16.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Color.White.copy(alpha = 0.07f))
            .border(1.dp, Color.White.copy(alpha = 0.12f), shape)
            .padding(14.dp)
            .semantics(mergeDescendants = true) {},
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        MarqueeServerMark(name = name, imageUrl = markUrl, size = 40.dp)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(name, color = MarqueeColors.Ink, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(address, color = MarqueeColors.InkTertiary, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Text(
            status,
            color = MarqueeColors.Warning,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier
                .clip(CircleShape)
                .background(MarqueeColors.Warning.copy(alpha = 0.08f))
                .border(1.dp, MarqueeColors.Warning.copy(alpha = 0.35f), CircleShape)
                .padding(horizontal = 10.dp, vertical = 5.dp),
        )
    }
}
