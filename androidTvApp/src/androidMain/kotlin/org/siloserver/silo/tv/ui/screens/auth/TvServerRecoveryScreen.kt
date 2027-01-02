package org.siloserver.silo.tv.ui.screens.auth

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinViewModel
import org.koin.core.parameter.parametersOf
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.stringResourceWithNames
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.common.recovery.ServerRecoveryViewModel
import org.siloserver.silo.common.recovery.badge
import org.siloserver.silo.common.recovery.lead
import org.siloserver.silo.common.recovery.title
import org.siloserver.silo.common.ui.marquee.ServerBranding
import org.siloserver.silo.common.ui.marquee.ServerBrandingCache
import org.siloserver.silo.repository.SavedServerCheck
import org.siloserver.silo.tv.ui.components.TvDialogOption
import org.siloserver.silo.tv.ui.components.TvOptionDialog
import org.siloserver.silo.tv.ui.components.marquee.TvMarqueeBody
import org.siloserver.silo.tv.ui.components.marquee.TvMarqueeButton
import org.siloserver.silo.tv.ui.components.marquee.TvMarqueeButtonKind
import org.siloserver.silo.tv.ui.components.marquee.TvMarqueeErrorText
import org.siloserver.silo.tv.ui.components.marquee.TvMarqueeHeadline
import org.siloserver.silo.tv.ui.components.marquee.TvMarqueeScreen
import org.siloserver.silo.tv.ui.components.marquee.TvMarqueeServerCard
import org.siloserver.silo.tv.ui.screens.servers.TvAccountsNavigation
import org.siloserver.silo.tv.ui.screens.servers.TvAccountsViewModel
import org.siloserver.silo.tv.ui.screens.servers.TvServerSwitchDestination

/**
 * The saved server answers but can't be used (silo-apple
 * `RestoredServerRecoveryView`): why, Try again, Manage servers and Forget
 * this server. Nothing saved changes until Forget is confirmed.
 *
 * @param problem What is wrong, and with which server. The page is about that one only.
 * @param onContinue The page has nothing more to say: open what a launch would now.
 * @param onChangeAccount Null while no other account can be opened.
 * @param onForgotten Where the TV goes once the server is forgotten. An open
 *   account's sign-out goes through [org.siloserver.silo.tv.auth.TvSignOut], whose result the navigator handles.
 */
@Composable
fun TvServerRecoveryScreen(
    problem: SavedServerCheck.Recovery,
    onContinue: () -> Unit,
    onManageServers: () -> Unit,
    onChangeAccount: (() -> Unit)?,
    onForgotten: (TvServerSwitchDestination) -> Unit,
    viewModel: ServerRecoveryViewModel = koinViewModel(parameters = { parametersOf(problem) }),
    accounts: TvAccountsViewModel = koinViewModel(),
    brandingCache: ServerBrandingCache = koinInject(),
) {
    val state by viewModel.uiState.collectAsState()
    val accountsState by accounts.uiState.collectAsState()
    val server = state.server
    var confirmsForget by remember { mutableStateOf(false) }
    val retryFocus = remember { FocusRequester() }
    var retryFocused by remember { mutableStateOf(false) }
    ClaimInitialFocus(retryFocus, { retryFocused }, "serverRecovery")

    LaunchedEffect(state.isDone) { if (state.isDone) onContinue() }
    LaunchedEffect(accountsState.navigation) {
        val navigation = accountsState.navigation as? TvAccountsNavigation.Switched ?: return@LaunchedEffect
        accounts.onNavigationConsumed()
        onForgotten(navigation.destination)
    }

    val name = server?.displayName ?: stringResource(CommonR.string.setup_recovery_serverFallback)
    TvMarqueeScreen(
        copy = {
            TvMarqueeServerCard(
                name = name,
                address = server?.let { ServerBranding.hostLabel(it.url) }.orEmpty(),
                markUrl = server?.let { brandingCache.branding(it.url)?.markUrl },
                status = stringResource(state.reason.badge),
            )
            TvMarqueeHeadline(stringResource(state.reason.title), Modifier.padding(top = 26.dp))
            TvMarqueeBody(state.reason.lead.text(), modifier = Modifier.padding(top = 13.dp))
            val error = state.message?.text()
                ?: stringResource(CommonR.string.setup_recovery_error_forgetFailed).takeIf { accountsState.removeFailed }
            error?.let {
                TvMarqueeErrorText(it, Modifier.padding(top = 10.dp).semantics { liveRegion = LiveRegionMode.Polite })
            }
            // Never disabled while checking: that would leave the remote with
            // nothing to focus. Presses are ignored instead.
            FlowRow(
                // The column clips when it scrolls: leave room for a focused button to grow.
                Modifier.fillMaxWidth().padding(top = 28.dp, bottom = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(11.dp),
                verticalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                TvMarqueeButton(
                    text = stringResource(if (state.isBusy) CommonR.string.notReady_checking else CommonR.string.common_tryAgain),
                    onClick = {
                        accounts.onRemoveFailedConsumed()
                        viewModel.retry()
                    },
                    isLoading = state.isBusy,
                    focusRequester = retryFocus,
                    modifier = Modifier.onFocusChanged { retryFocused = it.isFocused },
                )
                TvMarqueeButton(
                    text = stringResource(CommonR.string.setup_recovery_manageServers),
                    onClick = { if (!state.isBusy) onManageServers() },
                    kind = TvMarqueeButtonKind.Glass,
                )
                onChangeAccount?.let {
                    TvMarqueeButton(
                        text = stringResource(CommonR.string.changeAccount_title),
                        onClick = { if (!state.isBusy) it() },
                        kind = TvMarqueeButtonKind.Glass,
                    )
                }
                TvMarqueeButton(
                    text = stringResource(CommonR.string.setup_recovery_forget),
                    onClick = { if (!state.isBusy) confirmsForget = true },
                    kind = TvMarqueeButtonKind.Plain,
                )
            }
        },
        card = {},
    )

    if (confirmsForget && server != null && !state.isDone) {
        TvOptionDialog(
            title = stringResource(CommonR.string.setup_recovery_forgetTitle),
            options = listOf(
                TvDialogOption(
                    key = "confirm",
                    title = stringResource(CommonR.string.setup_recovery_forgetConfirm),
                    subtitle = stringResourceWithNames(CommonR.string.setup_recovery_forgetBody, name),
                    onClick = {
                        confirmsForget = false
                        viewModel.forget(accounts::onRemoveServer)
                    },
                ),
                TvDialogOption(
                    key = "cancel",
                    title = stringResource(CommonR.string.common_cancel),
                    onClick = { confirmsForget = false },
                ),
            ),
            onDismiss = { confirmsForget = false },
            initialFocusKey = "cancel",
        )
    }
}
