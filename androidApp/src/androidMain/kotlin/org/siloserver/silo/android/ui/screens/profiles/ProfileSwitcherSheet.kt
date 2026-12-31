package org.siloserver.silo.android.ui.screens.profiles

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.outlined.PersonAdd
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinViewModel
import org.siloserver.silo.android.ui.components.SiloDropdownMenu
import org.siloserver.silo.android.ui.components.SiloGlassSheet
import org.siloserver.silo.android.ui.components.SiloMenuItem
import org.siloserver.silo.android.ui.components.marquee.MarqueeErrorHaptic
import org.siloserver.silo.android.ui.components.marquee.MarqueeIconButton
import org.siloserver.silo.android.ui.screens.servers.AccountSwitchFailureDialog
import org.siloserver.silo.android.ui.screens.servers.ChangeAccountDestination
import org.siloserver.silo.android.ui.screens.servers.ChangeAccountViewModel
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.stringResourceWithNames
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.common.ui.marquee.MarqueeColors
import org.siloserver.silo.model.profile.Profile
import org.siloserver.silo.model.server.AccountCard
import org.siloserver.silo.model.server.AccountServerGroup
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.common.i18n.currentInterfaceLocale
import org.siloserver.silo.util.firstInitial

private val AvatarSize = 60.dp
private val TileMinWidth = 76.dp
private val TileSpacing = 8.dp
private val TileMargin = 6.dp
private val RowGlyph = 32.dp
private val RowSpacing = 12.dp
private val RowPadding = 16.dp

/**
 * The open account's profiles, then every saved account, over the screen the
 * profile menu was opened from (silo-apple `ProfileSwitcherSheet`). The open
 * profile stays open until another choice is made and its PIN, when it has
 * one, is accepted. Change Account's view model opens the accounts.
 *
 * @param onOpenProfile Another profile was chosen; the caller makes the switch.
 * @param onManageProfiles "Manage profiles": the picker, ready to edit.
 * @param onAccountDestination Where a chosen account leads, as on Change Account.
 * @param onPasswordChangeRequired The account must replace a temporary password first.
 * @param onBusyChange True from a choice until its outcome is settled, when nothing else may open over the sheet.
 */
@Composable
fun ProfileSwitcherSheet(
    onDismiss: () -> Unit,
    onOpenProfile: (ProfileChoice) -> Unit,
    onAddProfile: () -> Unit,
    onManageProfiles: () -> Unit,
    onAccountDestination: (ChangeAccountDestination) -> Unit,
    onAddServer: () -> Unit,
    onPasswordChangeRequired: () -> Unit,
    onBusyChange: (Boolean) -> Unit,
    viewModel: ProfileSwitcherViewModel = koinViewModel(),
    accountsViewModel: ChangeAccountViewModel = koinViewModel(),
    serverRegistry: ServerRegistry = koinInject(),
) {
    val state by viewModel.uiState.collectAsState()
    val accounts by accountsViewModel.uiState.collectAsState()
    val openAccount by serverRegistry.activeAccount.collectAsState()
    var openingAccountId by remember { mutableStateOf<String?>(null) }
    val busy = state.isBusy || accounts.isWorking

    val unsettled = busy || accounts.destination != null || accounts.failedSwitch != null
    DisposableEffect(unsettled) {
        onBusyChange(unsettled)
        onDispose { onBusyChange(false) }
    }
    LaunchedEffect(state.choice) { state.choice?.let(onOpenProfile) }
    LaunchedEffect(state.requiresPasswordChange) { if (state.requiresPasswordChange) onPasswordChangeRequired() }
    LaunchedEffect(accounts.destination) {
        val destination = accounts.destination ?: return@LaunchedEffect
        accountsViewModel.onDestinationConsumed()
        onAccountDestination(destination)
    }
    MarqueeErrorHaptic(state.pinErrorCount)

    if (accounts.failedSwitch != null) {
        AccountSwitchFailureDialog(accountsViewModel::retrySwitch, accountsViewModel::dismissSwitchFailure)
    }

    val pinProfile = state.pinProfile
    SiloGlassSheet(
        title = stringResource(CommonR.string.profiles_headline),
        onDismiss = onDismiss,
        canDismiss = !busy,
        leave = {
            MarqueeIconButton(
                icon = Icons.Filled.Close,
                contentDescription = stringResource(CommonR.string.common_cancel),
                onClick = onDismiss,
                enabled = !busy,
            )
        },
        step = pinProfile?.let { profile ->
            {
                PINEntryOverlay(
                    profile = profile,
                    isVerifying = state.pinIsVerifying,
                    error = state.pinError?.text(),
                    errorCount = state.pinErrorCount,
                    onPinComplete = viewModel::onPinEntered,
                    onDismiss = { if (!state.isBusy) viewModel.closePin() },
                )
            }
        },
        more = {
            Accounts(
                groups = accounts.groups,
                openingAccountId = openingAccountId.takeIf { accounts.isWorking },
                enabled = !busy,
                onAccount = { card ->
                    if (card.isCurrent && !card.account.needsSignIn) {
                        onDismiss()
                    } else {
                        openingAccountId = card.account.localAccountId
                        accountsViewModel.onAccount(card)
                    }
                },
                onAddAccount = accountsViewModel::onAddAccount,
                onAddServer = onAddServer,
            )
        },
    ) {
        Card {
            when {
                state.profiles.isNotEmpty() -> {
                    ProfileGrid(
                        profiles = state.profiles,
                        openProfileId = state.openProfileId,
                        canAdd = openAccount?.maxProfiles?.let { state.profiles.size < it } ?: true,
                        enabled = !busy,
                        onProfile = { if (it.id == state.openProfileId) onDismiss() else viewModel.choose(it) },
                        onAdd = onAddProfile,
                    )
                    RowDivider()
                    ActionRow(stringResource(CommonR.string.profiles_manageProfiles), Icons.Filled.Edit, enabled = !busy, onClick = onManageProfiles)
                }
                state.error != null -> {
                    Text(
                        state.error?.text().orEmpty(),
                        color = MarqueeColors.InkSecondary,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(RowPadding),
                    )
                    RowDivider()
                    ActionRow(stringResource(CommonR.string.common_retry), icon = null, enabled = !busy, onClick = viewModel::retry)
                }
                else -> Box(Modifier.fillMaxWidth().padding(vertical = 40.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = MarqueeColors.Ink, strokeWidth = 2.dp, modifier = Modifier.size(28.dp))
                }
            }
        }
    }
}

/** Every saved account, the open one first; the rest keep Change Account's order. */
@Composable
private fun Accounts(
    groups: List<AccountServerGroup>,
    openingAccountId: String?,
    enabled: Boolean,
    onAccount: (AccountCard) -> Unit,
    onAddAccount: (serverId: String) -> Unit,
    onAddServer: () -> Unit,
) {
    Text(
        stringResource(CommonR.string.accounts_title),
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
        color = MarqueeColors.InkSecondary,
        modifier = Modifier.padding(start = RowPadding, end = RowPadding, top = 24.dp, bottom = 10.dp).semantics { heading() },
    )
    Card {
        groups.flatMap { group -> group.accounts.map { group to it } }
            .sortedByDescending { (_, card) -> card.isCurrent }
            .forEach { (group, card) ->
                AccountRow(
                    card = card,
                    serverName = group.server.displayName,
                    isOpening = openingAccountId == card.account.localAccountId,
                    enabled = enabled,
                    onClick = { onAccount(card) },
                )
                RowDivider()
            }
        AddAccountRow(groups, enabled = enabled, onAddAccount = onAddAccount, onAddServer = onAddServer)
    }
}

/** Rows of one lighter card on the glass, as an inset list on iOS. */
@Composable
private fun Card(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(26.dp)).background(Color.White.copy(alpha = 0.07f)), content = content)
}

@Composable
private fun RowDivider() {
    HorizontalDivider(Modifier.padding(horizontal = RowPadding), color = Color.White.copy(alpha = 0.14f))
}

/** As many equal columns as fit, filled from the start, so a short last row lines up with the ones above. */
@Composable
private fun ProfileGrid(
    profiles: List<Profile>,
    openProfileId: String?,
    canAdd: Boolean,
    enabled: Boolean,
    onProfile: (Profile) -> Unit,
    onAdd: () -> Unit,
) {
    // Names grow with the text size, so the columns do too.
    val tileWidth = TileMinWidth * LocalDensity.current.fontScale.coerceAtLeast(1f)
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = RowPadding, vertical = 20.dp - TileMargin)) {
        val perRow = ((maxWidth + TileSpacing) / (tileWidth + TileSpacing)).toInt().coerceAtLeast(1)
        // Null is Add, after the profiles.
        val tiles: List<Profile?> = if (canAdd) profiles + null else profiles
        Column(verticalArrangement = Arrangement.spacedBy(16.dp - TileMargin * 2)) {
            tiles.chunked(perRow).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(TileSpacing), verticalAlignment = Alignment.Top) {
                    row.forEach { profile ->
                        Box(Modifier.weight(1f), contentAlignment = Alignment.TopCenter) {
                            if (profile != null) {
                                ProfileTile(
                                    profile = profile,
                                    size = AvatarSize,
                                    isCurrent = profile.id == openProfileId,
                                    margin = TileMargin,
                                    enabled = enabled,
                                    onTap = { onProfile(profile) },
                                )
                            } else {
                                Box(Modifier.padding(TileMargin)) {
                                    AddProfileTile(AvatarSize, stringResource(CommonR.string.profiles_add), enabled = enabled, onClick = onAdd)
                                }
                            }
                        }
                    }
                    repeat(perRow - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}

@Composable
private fun AccountRow(card: AccountCard, serverName: String, isOpening: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val account = card.account
    val name = account.username?.takeIf { it.isNotBlank() } ?: stringResource(CommonR.string.account_fallbackName)
    val profiles = card.profileCount.takeIf { it > 0 }?.let { pluralStringResource(CommonR.plurals.account_profiles_count, it, it) }
    val signInAgain = stringResource(CommonR.string.picker_signInAgain).takeIf { account.needsSignIn }
    val isCurrent = card.isCurrent && !account.needsSignIn
    SheetRow(enabled = enabled, onClick = onClick, isSelected = isCurrent) {
        Box(Modifier.size(RowGlyph).background(Color.White.copy(alpha = 0.16f), CircleShape), contentAlignment = Alignment.Center) {
            Text(name.firstInitial(currentInterfaceLocale()).orEmpty(), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        }
        Column(Modifier.weight(1f)) {
            Text(name, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(
                buildAnnotatedString {
                    append(serverName)
                    if (signInAgain != null) {
                        append(" · ")
                        withStyle(SpanStyle(color = MarqueeColors.Warning)) { append(signInAgain) }
                    } else if (profiles != null) {
                        append(" · $profiles")
                    }
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MarqueeColors.InkSecondary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (isOpening) {
            CircularProgressIndicator(color = MarqueeColors.Ink, strokeWidth = 2.dp, modifier = Modifier.size(20.dp))
        } else if (isCurrent) {
            Icon(Icons.Filled.Check, contentDescription = null)
        }
    }
}

/** Opens a menu of where the account goes: a saved server, or a new one. */
@Composable
private fun AddAccountRow(
    groups: List<AccountServerGroup>,
    enabled: Boolean,
    onAddAccount: (serverId: String) -> Unit,
    onAddServer: () -> Unit,
) {
    var choosing by remember { mutableStateOf(false) }
    Box {
        ActionRow(stringResource(CommonR.string.changeAccount_addAccount), Icons.Filled.Add, enabled = enabled, onClick = { choosing = true })
        SiloDropdownMenu(expanded = choosing, onDismissRequest = { choosing = false }) {
            groups.forEach { group ->
                SiloMenuItem(
                    label = stringResourceWithNames(CommonR.string.accounts_addAccountOnServer, group.server.displayName),
                    icon = Icons.Outlined.PersonAdd,
                    onClick = {
                        choosing = false
                        onAddAccount(group.server.id)
                    },
                )
            }
            SiloMenuItem(
                label = stringResource(CommonR.string.accounts_addAServer),
                icon = Icons.Filled.Add,
                onClick = {
                    choosing = false
                    onAddServer()
                },
            )
        }
    }
}

/** Lines up with the account rows: the symbol in the avatar's column. */
@Composable
private fun ActionRow(label: String, icon: ImageVector?, enabled: Boolean, onClick: () -> Unit) {
    SheetRow(enabled = enabled, onClick = onClick) {
        if (icon != null) {
            Box(Modifier.width(RowGlyph), contentAlignment = Alignment.Center) {
                Icon(icon, contentDescription = null, modifier = Modifier.size(22.dp))
            }
        }
        Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
    }
}

@Composable
private fun SheetRow(
    enabled: Boolean,
    onClick: () -> Unit,
    isSelected: Boolean = false,
    content: @Composable RowScope.() -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics(mergeDescendants = true) { if (isSelected) selected = true }
            .heightIn(min = 56.dp)
            .alpha(if (enabled) 1f else 0.6f)
            .padding(horizontal = RowPadding, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(RowSpacing),
        content = content,
    )
}
