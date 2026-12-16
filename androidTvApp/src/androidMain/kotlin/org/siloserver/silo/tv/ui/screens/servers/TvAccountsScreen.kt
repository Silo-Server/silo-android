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
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinViewModel
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.displayUppercase
import org.siloserver.silo.common.i18n.stringResourceWithNames
import org.siloserver.silo.common.sync.TvInboxItem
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
import org.siloserver.silo.tv.ui.focus.TvContentInitialFocusMaxAttempts
import org.siloserver.silo.tv.ui.focus.requestFocusUntilObserved
import org.siloserver.silo.tv.ui.screens.auth.TvSyncServiceDialog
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
 * SILO SYNC
 *   Set Up with Silo Sync                         ›
 *   Invitations and removal notices
 * HOME
 *   alex                               1 profile  ›
 *   sam                               2 profiles  ›
 *   Add an account on Home                        ›
 *   Rename Server                   10.0.0.5:8413 ›
 *   Remove Server
 * Add a server                                    ›
 * Advanced options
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
    onSyncPairing: () -> Unit,
    /** Sign in on the now-active server; a saved account's username fills the form. */
    onSignIn: (username: String?) -> Unit,
    onSwitched: (TvServerSwitchDestination) -> Unit,
    onBack: () -> Unit,
    viewModel: TvAccountsViewModel = koinViewModel(),
) {
    val receiver = koinInject<TvSync>()
    val review = rememberTvInboxReview(receiver)
    val inbox by receiver.accountInbox.collectAsState()
    val inboxFailed by receiver.inboxFailed.collectAsState()
    var advanced by rememberSaveable { mutableStateOf(false) }
    var services by remember { mutableStateOf(false) }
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

    val rows = remember(state.servers, inbox, inboxFailed, advanced) {
        accountsRows(state.servers, inbox, inboxFailed, advanced)
    }
    fun serverName(serverId: String): String? =
        state.servers.firstOrNull { it.server.id == serverId }?.server?.displayName
    val list = rememberLazyListState()
    val requester = remember { FocusRequester() }
    var requested by remember { mutableStateOf<String?>(null) }
    var focused by remember { mutableStateOf<String?>(null) }
    var previousInvitations by remember { mutableStateOf(emptyList<String>()) }
    val keys = rows.map { it.key }
    LaunchedEffect(keys, state.loaded) {
        if (!state.loaded) return@LaunchedEffect
        val invitations = inbox.filter { it.invitation }.map { it.key }
        val target = when {
            focused == null -> invitations.firstOrNull()
                ?: rows.firstOrNull { it is AccountsRow.Account }?.key
                ?: SyncPairingKey
            focused in keys -> null
            else -> removedInvitationTarget(focused, previousInvitations, invitations) ?: SyncPairingKey
        }
        previousInvitations = invitations
        if (target == null) return@LaunchedEffect
        requested = target
        // The first saved account may follow several empty servers. Place
        // the lazy row before asking for focus, including on a long inbox.
        val index = keys.indexOf(target)
        withFrameNanos { }
        if (list.layoutInfo.visibleItemsInfo.none { it.key == target }) list.scrollToItem(index)
        requestFocusUntilObserved(
            maxAttempts = TvContentInitialFocusMaxAttempts,
            awaitAttempt = { withFrameNanos { } },
            requestFocus = requester::requestFocus,
            isFocused = { focused == target },
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(SettingsBackground)
            .padding(start = 64.dp, top = Spacing.safeArea, end = 44.dp),
    ) {
        SettingsPaneHeader(
            icon = Icons.Outlined.Dns,
            title = stringResource(CommonR.string.accounts_title),
            blurb = stringResource(CommonR.string.servers_accounts_blurb),
        )
        LazyColumn(
            state = list,
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(SettingsGroupRowSpacing),
            contentPadding = PaddingValues(bottom = Spacing.xxxl),
        ) {
            items(rows, key = { it.key }) { row ->
                val focus = Modifier
                    .then(if (row.key == requested) Modifier.focusRequester(requester) else Modifier)
                    .onFocusChanged { if (it.isFocused) focused = row.key }
                when (row) {
                    AccountsRow.SyncHeader -> ServerSectionLabel(stringResource(CommonR.string.sync_title))
                    AccountsRow.Pair -> SettingsActionRow(
                        label = stringResource(CommonR.string.siloSync_showQR),
                        onClick = onSyncPairing,
                        modifier = focus,
                    )
                    AccountsRow.InvitationsHeader -> ServerSectionLabel(stringResource(CommonR.string.sync_tvInvitations))
                    is AccountsRow.Inbox -> {
                        val label = if (row.entry.invitation) row.entry.rowLabel()
                            else stringResource(CommonR.string.sync_tvRemoved) + " · " + row.entry.label.replace('\n', ' ')
                        SettingsActionRow(
                            label = if (review.pendingKey == row.key) stringResource(CommonR.string.common_loading) else label,
                            onClick = { review.open(row.entry) },
                            modifier = focus.semantics { if (review.pendingKey != null) disabled() },
                        )
                    }
                    AccountsRow.SyncFailure -> SettingsFooterText(stringResource(CommonR.string.sync_retry))
                    AccountsRow.Retry -> SettingsActionRow(
                        label = stringResource(CommonR.string.common_tryAgain),
                        onClick = receiver::requestInboxRefresh,
                        modifier = focus,
                    )
                    AccountsRow.Advanced -> {
                        val description = stringResource(
                            if (advanced) CommonR.string.setup_advanced_expanded else CommonR.string.setup_advanced_collapsed,
                        )
                        SettingsActionRow(
                            label = stringResource(if (advanced) CommonR.string.setup_advanced_hide else CommonR.string.setup_advanced_show),
                            onClick = { advanced = !advanced },
                            modifier = focus.semantics { stateDescription = description },
                        )
                    }
                    AccountsRow.Services -> SettingsActionRow(
                        label = stringResource(CommonR.string.sync_selectService),
                        onClick = { services = true },
                        modifier = focus,
                    )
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
                        modifier = focus,
                    )
                    is AccountsRow.Remove -> SettingsActionRow(
                        label = stringResource(CommonR.string.settings_accounts_remove),
                        onClick = { confirmRemove = row.server },
                        modifier = focus,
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
        }
    }

    TvInboxDialogs(receiver, inbox, review)
    if (services) TvSyncServiceDialog(sync = receiver, onDismiss = { services = false })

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

    data object SyncHeader : AccountsRow { override val key = "sync-header" }
    data object Pair : AccountsRow { override val key = SyncPairingKey }
    data object InvitationsHeader : AccountsRow { override val key = "invitations-header" }
    data class Inbox(val entry: TvInboxItem) : AccountsRow { override val key = entry.key }
    data object SyncFailure : AccountsRow { override val key = "sync-failure" }
    data object Retry : AccountsRow { override val key = "sync-retry" }
    data object Advanced : AccountsRow { override val key = "advanced" }
    data object Services : AccountsRow { override val key = "sync-services" }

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

private fun accountsRows(
    servers: List<TvAccountsServer>,
    inbox: List<TvInboxItem>,
    inboxFailed: Boolean,
    advanced: Boolean,
): List<AccountsRow> = buildList {
    add(AccountsRow.SyncHeader)
    add(AccountsRow.Pair)
    val (offers, removals) = inbox.partition { it.invitation }
    if (offers.isNotEmpty()) add(AccountsRow.InvitationsHeader)
    offers.forEach { add(AccountsRow.Inbox(it)) }
    if (inboxFailed) {
        add(AccountsRow.SyncFailure)
        add(AccountsRow.Retry)
    }
    removals.forEach { add(AccountsRow.Inbox(it)) }
    servers.forEach { group ->
        add(AccountsRow.Server(group.server))
        group.accounts.forEach { add(AccountsRow.Account(it)) }
        add(AccountsRow.AddAccount(group.server))
        add(AccountsRow.Rename(group.server))
        add(AccountsRow.Remove(group.server))
    }
    add(AccountsRow.AddServer)
    add(AccountsRow.Advanced)
    if (advanced) add(AccountsRow.Services)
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
        text = name.displayUppercase(),
        style = SettingsGroupHeaderStyle(),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.padding(start = 12.dp, top = 12.dp, bottom = 2.dp).semantics { heading() },
    )
}
