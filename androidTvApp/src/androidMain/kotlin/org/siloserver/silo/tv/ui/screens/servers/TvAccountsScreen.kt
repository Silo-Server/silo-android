package org.siloserver.silo.tv.ui.screens.servers

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinViewModel
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.stringResourceWithNames
import org.siloserver.silo.common.sync.TvSync
import org.siloserver.silo.model.server.AccountEntry
import org.siloserver.silo.model.server.ServerEntry
import org.siloserver.silo.tv.ui.components.TvDialog
import org.siloserver.silo.tv.ui.components.TvDialogAction
import org.siloserver.silo.tv.ui.components.TvDialogActionStyle
import org.siloserver.silo.tv.ui.components.TvDialogOption
import org.siloserver.silo.tv.ui.components.TvOptionDialog
import org.siloserver.silo.tv.ui.components.TvSignOutDialog
import org.siloserver.silo.tv.ui.components.TvTextInputDialog
import org.siloserver.silo.tv.ui.focus.rememberTvContentInitialFocus
import org.siloserver.silo.tv.ui.screens.settings.SettingsActionRow
import org.siloserver.silo.tv.ui.screens.settings.SettingsBackground
import org.siloserver.silo.tv.ui.screens.settings.SettingsFooterText
import org.siloserver.silo.tv.ui.screens.settings.SettingsGroupHeaderStyle
import org.siloserver.silo.tv.ui.screens.settings.SettingsGroupRowSpacing
import org.siloserver.silo.tv.ui.screens.settings.SettingsPaneHeader
import org.siloserver.silo.tv.ui.screens.settings.SettingsValueRow
import org.siloserver.silo.tv.ui.theme.Spacing

/**
 * Settings › Accounts on Android TV (multi-account spec §4.5), in place of
 * the old server list, laid out as Roku's Accounts pane:
 *
 * ```
 * [≡] Accounts
 *     Servers and the accounts signed in to them on this TV.
 * HOME
 *   alex                               1 profile  ›
 *   sam                               2 profiles  ›
 *   Add an account on Home                        ›
 *   Rename Server                   10.0.0.5:8413 ›
 *   Remove Server
 * Add a server                                    ›
 * Signing out of an account removes it …
 * ```
 *
 * An account's page names it with its profiles and offers Sign in again and
 * Sign out. Switching between accounts happens in Change Account, not here.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun TvAccountsScreen(
    onAddServer: () -> Unit,
    /** Sign in on the now-active server; a saved account's username fills the form. */
    onSignIn: (username: String?) -> Unit,
    onSwitched: (TvServerSwitchDestination) -> Unit,
    onBack: () -> Unit,
    viewModel: TvAccountsViewModel = koinViewModel(),
) {
    val receiver = koinInject<TvSync>()
    LaunchedEffect(receiver) { receiver.requestInboxRefresh() }
    val inbox by receiver.accountInbox.collectAsState()
    var reviewKey by remember { mutableStateOf<String?>(null) }
    var pendingKey by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val state by viewModel.uiState.collectAsState()
    var openAccount by remember { mutableStateOf<AccountEntry?>(null) }
    var confirmSignOut by remember { mutableStateOf<AccountEntry?>(null) }
    var renameServer by remember { mutableStateOf<ServerEntry?>(null) }
    var confirmRemove by remember { mutableStateOf<ServerEntry?>(null) }

    BackHandler(enabled = true) { onBack() }

    LaunchedEffect(state.navigation) {
        val navigation = state.navigation ?: return@LaunchedEffect
        viewModel.onNavigationConsumed()
        when (navigation) {
            is TvAccountsNavigation.SignIn -> onSignIn(navigation.username)
            is TvAccountsNavigation.Switched -> onSwitched(navigation.destination)
        }
    }

    val context = LocalContext.current
    LaunchedEffect(state.removeFailed) {
        if (state.removeFailed) {
            viewModel.onRemoveFailedConsumed()
            Toast.makeText(context, TV_REMOVE_SERVER_FAILED, Toast.LENGTH_LONG).show()
        }
    }

    val rows = remember(state.servers) { accountsRows(state.servers) }
    fun serverName(serverId: String): String? =
        state.servers.firstOrNull { it.server.id == serverId }?.server?.displayName
    val firstFocus = remember { FocusRequester() }
    val firstFocusKey = rows.firstOrNull { it is AccountsRow.Account }?.key
        ?: rows.firstOrNull { it is AccountsRow.AddAccount }?.key
        ?: AccountsRow.AddServer.key
    // The rows are lazy, so the first request can land before placement; this
    // retries until focus is actually observed.
    val contentInitialFocus = rememberTvContentInitialFocus(target = firstFocus, contentKey = firstFocusKey)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .then(contentInitialFocus)
            .background(SettingsBackground)
            .padding(start = 64.dp, top = Spacing.safeArea, end = 44.dp),
    ) {
        SettingsPaneHeader(
            icon = Icons.Outlined.Dns,
            title = stringResource(CommonR.string.accounts_title),
            blurb = stringResource(CommonR.string.servers_accounts_blurb),
        )
        LazyColumn(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(SettingsGroupRowSpacing),
            contentPadding = PaddingValues(bottom = Spacing.xxxl),
        ) {
            items(rows, key = { it.key }) { row ->
                val focus = if (row.key == firstFocusKey) Modifier.focusRequester(firstFocus) else Modifier
                when (row) {
                    is AccountsRow.Server -> ServerSectionLabel(row.server.displayName)
                    is AccountsRow.Account -> SettingsValueRow(
                        label = row.account.displayName(),
                        value = accountValue(row.account, current = row.account.localAccountId == state.activeAccountId),
                        onClick = { openAccount = row.account },
                        modifier = focus,
                    )
                    is AccountsRow.AddAccount -> SettingsActionRow(
                        label = stringResourceWithNames(CommonR.string.accounts_addAccountOnServer, row.server.displayName),
                        onClick = { viewModel.onAddAccount(row.server.id) },
                        modifier = focus,
                    )
                    is AccountsRow.Rename -> SettingsValueRow(
                        label = stringResource(CommonR.string.settings_accounts_rename),
                        value = serverHost(row.server.url),
                        onClick = { renameServer = row.server },
                    )
                    is AccountsRow.Remove -> SettingsActionRow(
                        label = stringResource(CommonR.string.settings_accounts_remove),
                        onClick = { confirmRemove = row.server },
                        destructive = true,
                    )
                    AccountsRow.AddServer -> SettingsActionRow(
                        label = stringResource(CommonR.string.accounts_addAServer),
                        onClick = onAddServer,
                        modifier = focus.padding(top = 10.dp),
                    )
                    AccountsRow.Footer -> SettingsFooterText(
                        text = stringResource(CommonR.string.servers_accounts_footer),
                        modifier = Modifier.padding(top = 10.dp),
                    )
                }
            }
            // Stable keys and the existing firstFocusKey keep a background arrival
            // from moving focus away from the current account.
            items(inbox, key = { it.key }) { entry ->
                SettingsValueRow(
                    label = stringResource(if (entry.invitation) CommonR.string.sync_tvInvitations else CommonR.string.sync_tvRemoved),
                    value = if (pendingKey == entry.key) stringResource(CommonR.string.common_loading) else entry.label.replace('\n', ' '),
                    onClick = { if (pendingKey == null) reviewKey = entry.key },
                )
            }
        }
    }

    val review = inbox.firstOrNull { it.key == reviewKey }
    LaunchedEffect(reviewKey, review) {
        if (review == null) reviewKey = null
    }
    if (review != null) {
        fun respond(accept: Boolean) {
            if (pendingKey != null) return
            pendingKey = review.key
            reviewKey = null
            scope.launch {
                try {
                    if (!receiver.respond(review, accept)) {
                        Toast.makeText(context, CommonR.string.sync_retry, Toast.LENGTH_LONG).show()
                    }
                } finally {
                    pendingKey = null
                }
            }
        }
        TvDialog(
            title = stringResource(if (review.invitation) CommonR.string.sync_offer else CommonR.string.sync_tvRemoved),
            message = review.label,
            width = 620.dp,
            onDismissRequest = { reviewKey = null },
            actions = if (review.invitation) listOf(
                TvDialogAction(stringResource(CommonR.string.sync_tvLater), { reviewKey = null }),
                TvDialogAction(stringResource(CommonR.string.accounts_addAccount), { respond(true) }, TvDialogActionStyle.Primary),
                TvDialogAction(stringResource(CommonR.string.sync_tvDecline), { respond(false) }, TvDialogActionStyle.Destructive),
            ) else listOf(TvDialogAction(stringResource(CommonR.string.common_done), { respond(false) })),
        )
    }

    // An account's page: who it is, its profiles, Sign in again and Sign out.
    openAccount?.let { account ->
        TvDialog(
            title = account.displayName(),
            message = accountPageMessage(account, serverName(account.serverId).orEmpty()),
            onDismissRequest = { openAccount = null },
            actions = listOf(
                TvDialogAction(
                    label = stringResource(CommonR.string.account_signInAgain),
                    onClick = {
                        openAccount = null
                        viewModel.onSignInAgain(account)
                    },
                ),
                TvDialogAction(
                    label = stringResource(CommonR.string.settings_signOut),
                    onClick = {
                        openAccount = null
                        confirmSignOut = account
                    },
                    style = TvDialogActionStyle.Destructive,
                ),
            ),
        )
    }

    confirmSignOut?.let { account ->
        TvSignOutDialog(
            accountName = account.username?.takeIf { it.isNotBlank() } ?: stringResource(CommonR.string.servers_thisAccount),
            serverName = serverName(account.serverId),
            serverId = account.serverId,
            onSignOut = { removeServer ->
                confirmSignOut = null
                viewModel.onSignOut(account, removeServer)
            },
            onDismiss = { confirmSignOut = null },
        )
    }

    renameServer?.let { server ->
        TvTextInputDialog(
            title = stringResource(CommonR.string.settings_accounts_rename),
            label = stringResource(CommonR.string.servers_rename_name),
            confirmLabel = stringResource(CommonR.string.accounts_rename),
            initialValue = server.displayName,
            // Blank goes back to the name the server gives itself.
            allowBlank = true,
            onConfirm = { name ->
                renameServer = null
                viewModel.onRename(server.id, name)
            },
            onDismiss = { renameServer = null },
        )
    }

    confirmRemove?.let { server ->
        TvOptionDialog(
            title = stringResourceWithNames(CommonR.string.accounts_remove_title, server.displayName),
            options = listOf(
                TvDialogOption(
                    key = "confirm",
                    title = stringResource(CommonR.string.accounts_remove_server),
                    subtitle = stringResource(CommonR.string.servers_remove_optionDetail),
                    onClick = {
                        confirmRemove = null
                        viewModel.onRemoveServer(server.id)
                    },
                ),
                TvDialogOption(
                    key = "cancel",
                    title = stringResource(CommonR.string.common_cancel),
                    onClick = { confirmRemove = null },
                ),
            ),
            onDismiss = { confirmRemove = null },
            initialFocusKey = "cancel",
        )
    }
}

private sealed interface AccountsRow {
    val key: String

    data class Server(val server: ServerEntry) : AccountsRow {
        override val key = "server/${server.id}"
    }

    data class Account(val account: AccountEntry) : AccountsRow {
        override val key = "account/${account.localAccountId}"
    }

    data class AddAccount(val server: ServerEntry) : AccountsRow {
        override val key = "add-account/${server.id}"
    }

    data class Rename(val server: ServerEntry) : AccountsRow {
        override val key = "rename/${server.id}"
    }

    data class Remove(val server: ServerEntry) : AccountsRow {
        override val key = "remove/${server.id}"
    }

    data object AddServer : AccountsRow {
        override val key = "add-server"
    }

    data object Footer : AccountsRow {
        override val key = "footer"
    }
}

private fun accountsRows(servers: List<TvAccountsServer>): List<AccountsRow> = buildList {
    servers.forEach { group ->
        add(AccountsRow.Server(group.server))
        group.accounts.forEach { add(AccountsRow.Account(it)) }
        add(AccountsRow.AddAccount(group.server))
        add(AccountsRow.Rename(group.server))
        add(AccountsRow.Remove(group.server))
    }
    add(AccountsRow.AddServer)
    add(AccountsRow.Footer)
}

/** Management screens say "Account", never "User" (spec §2). */
@Composable
private fun AccountEntry.displayName(): String =
    username?.takeIf { it.isNotBlank() } ?: stringResource(CommonR.string.settings_accounts_account)

/**
 * "2 profiles", "1 profile", or "Sign in again" (Roku `accountValue`), led by
 * "Current" on the open account so the list shows which one is in use.
 */
@Composable
private fun accountValue(account: AccountEntry, current: Boolean): String {
    if (account.needsSignIn) return stringResource(CommonR.string.account_signInAgain)
    val profiles = account.cachedProfiles.size.takeIf { it > 0 }?.let {
        pluralStringResource(CommonR.plurals.account_profiles_count, it, it)
    }
    val currentLabel = stringResource(CommonR.string.changeAccount_current)
    return listOfNotNull(currentLabel.takeIf { current }, profiles).joinToString(" · ")
}

/** The address without its scheme, as Rename Server's value shows it. */
private fun serverHost(url: String): String = url.substringAfter("://").trimEnd('/')

@Composable
private fun accountPageMessage(account: AccountEntry, serverName: String): String {
    val profiles = account.cachedProfiles
    val profileLine = profiles.takeIf { it.isNotEmpty() }?.let {
        pluralStringResource(CommonR.plurals.servers_accountPage_profiles, it.size, it.size, it.joinToString(", ") { profile -> profile.name })
    }
    val signInLine = stringResource(CommonR.string.servers_accountPage_needsSignIn).takeIf { account.needsSignIn }
    return buildString {
        append(serverName)
        if (profileLine != null) append("\n").append(profileLine)
        if (signInLine != null) append("\n").append(signInLine)
    }
}

/** A server's name above its rows, as a settings group header. */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun ServerSectionLabel(name: String) {
    Text(
        text = name.uppercase(),
        style = SettingsGroupHeaderStyle(),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.padding(start = 12.dp, top = 12.dp, bottom = 2.dp),
    )
}
