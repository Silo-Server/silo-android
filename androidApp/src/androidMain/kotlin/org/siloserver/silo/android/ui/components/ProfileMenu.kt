package org.siloserver.silo.android.ui.components

import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Logout
import androidx.compose.material.icons.outlined.Groups
import androidx.compose.material.icons.outlined.Inbox
import androidx.compose.material.icons.outlined.People
import androidx.compose.material.icons.outlined.PersonAdd
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.SwitchAccount
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.produceState
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.koin.compose.koinInject
import org.siloserver.silo.android.ui.navigation.LocalAddProfile
import org.siloserver.silo.android.ui.screens.profiles.ProfileAvatar
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.ui.components.avatarRef
import org.siloserver.silo.model.profile.Profile
import org.siloserver.silo.model.server.ProfileMenuRow
import org.siloserver.silo.model.server.profileMenuRow
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.network.TokenManager

/**
 * Profile dropdown shared by Home, Libraries and the top bar.
 * Requests and Watch Party appear when their callbacks are available.
 * [profileMenuRow] chooses Switch profile, Add profile or neither for the active account.
 */
@Composable
fun ProfileMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    onSettingsClick: () -> Unit,
    onSwitchProfileClick: () -> Unit,
    onChangeAccountClick: () -> Unit,
    // True for "Sign out & remove server".
    onSignOutClick: (removeServer: Boolean) -> Unit,
    onRequestsClick: (() -> Unit)? = null,
    onWatchPartyClick: (() -> Unit)? = null,
    // Who is signed in, for the header. Null hides the header.
    activeProfile: Profile? = null,
) {
    var confirmSignOut by rememberSaveable { mutableStateOf(false) }
    val serverRegistry: ServerRegistry = koinInject()
    val activeServer by serverRegistry.activeEntry.collectAsState()
    val activeAccount by serverRegistry.activeAccount.collectAsState()
    val accounts by serverRegistry.accounts.collectAsState()
    val addProfile = LocalAddProfile.current
    val tokenManager: TokenManager = koinInject()
    // A remote-playback handoff session can neither switch nor add.
    val isHandoffSession by produceState(false, expanded) {
        value = expanded && tokenManager.hasTemporaryScope()
    }
    // From the account's cached list and limit, which the picker's loads and
    // the launch and return refreshes keep current.
    val profileRow = activeAccount.profileMenuRow(isHandoffSession)
    // The username only tells accounts apart when the server has more than one (spec §4.3).
    val username = activeAccount?.username?.takeIf { name ->
        name.isNotBlank() && accounts.count { it.serverId == activeServer?.id } > 1
    }

    val hasFeatureGroup = onRequestsClick != null || onWatchPartyClick != null

    SiloDropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismissRequest,
        modifier = Modifier.widthIn(min = 300.dp),
    ) {
        if (activeProfile != null) {
            val switches = profileRow == ProfileMenuRow.SwitchProfile
            SiloMenuHeader(
                title = activeProfile.name,
                detail = activeServer?.let { server -> listOfNotNull(server.displayName, username).joinToString(" · ") },
                onClick = if (switches) {
                    {
                        onDismissRequest()
                        onSwitchProfileClick()
                    }
                } else {
                    null
                },
                onClickLabel = stringResource(CommonR.string.menu_profileMenu_switchProfile),
                leading = {
                    ProfileAvatar(avatar = activeProfile.avatarRef(), name = activeProfile.name, size = ProfileMenuAvatarSize)
                },
            )
            SiloMenuDivider()
        }
        if (onRequestsClick != null) {
            SiloMenuItem(
                label = stringResource(CommonR.string.menu_requests),
                icon = Icons.Outlined.Inbox,
                iconWidth = ProfileMenuAvatarSize,
                onClick = {
                    onDismissRequest()
                    onRequestsClick()
                },
            )
        }
        if (onWatchPartyClick != null) {
            SiloMenuItem(
                label = stringResource(CommonR.string.menu_profileMenu_watchParty),
                icon = Icons.Outlined.Groups,
                iconWidth = ProfileMenuAvatarSize,
                onClick = {
                    onDismissRequest()
                    onWatchPartyClick()
                },
            )
        }
        SiloMenuItem(
            label = stringResource(CommonR.string.menu_settings),
            icon = Icons.Outlined.Settings,
            iconWidth = ProfileMenuAvatarSize,
            showDivider = hasFeatureGroup,
            onClick = {
                onDismissRequest()
                onSettingsClick()
            },
        )
        when (profileRow) {
            // The header does this once it shows who is signed in.
            ProfileMenuRow.SwitchProfile -> if (activeProfile == null) SiloMenuItem(
                label = stringResource(CommonR.string.menu_profileMenu_switchProfile),
                icon = Icons.Outlined.People,
                iconWidth = ProfileMenuAvatarSize,
                onClick = {
                    onDismissRequest()
                    onSwitchProfileClick()
                },
            )
            // Sentence case, as this menu's other rows; TV uses menu_addProfile.
            ProfileMenuRow.AddProfile -> SiloMenuItem(
                label = stringResource(CommonR.string.profiles_addProfile),
                icon = Icons.Outlined.PersonAdd,
                iconWidth = ProfileMenuAvatarSize,
                onClick = {
                    onDismissRequest()
                    addProfile()
                },
            )
            ProfileMenuRow.None -> Unit
        }
        SiloMenuItem(
            label = stringResource(CommonR.string.changeAccount_menu),
            icon = Icons.Outlined.SwitchAccount,
            iconWidth = ProfileMenuAvatarSize,
            onClick = {
                onDismissRequest()
                onChangeAccountClick()
            },
        )
        SiloMenuItem(
            label = stringResource(CommonR.string.common_signOut),
            icon = Icons.AutoMirrored.Outlined.Logout,
            iconWidth = ProfileMenuAvatarSize,
            destructive = true,
            showDivider = true,
            onClick = {
                onDismissRequest()
                confirmSignOut = true
            },
        )
    }

    SignOutConfirmDialog(
        visible = confirmSignOut,
        onConfirm = {
            confirmSignOut = false
            onSignOutClick(false)
        },
        onDismiss = { confirmSignOut = false },
        onConfirmAndRemoveServer = {
            confirmSignOut = false
            onSignOutClick(true)
        },
    )
}

private val ProfileMenuAvatarSize = 40.dp
