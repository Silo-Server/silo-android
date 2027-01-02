package org.siloserver.silo.android.ui.components

import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Logout
import androidx.compose.material.icons.outlined.CalendarMonth
import androidx.compose.material.icons.outlined.Groups
import androidx.compose.material.icons.outlined.Inbox
import androidx.compose.material.icons.outlined.People
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.koin.compose.koinInject
import org.siloserver.silo.android.ui.navigation.LocalProfileSwitcher
import org.siloserver.silo.android.ui.screens.profiles.ProfileAvatar
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.ui.components.avatarRef
import org.siloserver.silo.model.profile.Profile
import org.siloserver.silo.network.ServerRegistry

/** Opens Calendar from the profile menu; null while Calendar has its own tab, which hides the entry. */
val LocalOpenCalendar = compositionLocalOf<(() -> Unit)?> { null }

/**
 * Profile dropdown shared by Home, Libraries and the top bar.
 * Requests and Watch Party appear when their callbacks are available.
 * The name at the top opens the profile and account switcher ([LocalProfileSwitcher]).
 */
@Composable
fun ProfileMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    onSettingsClick: () -> Unit,
    // True for "Sign out & remove server".
    onSignOutClick: (removeServer: Boolean) -> Unit,
    onRequestsClick: (() -> Unit)? = null,
    onWatchPartyClick: (() -> Unit)? = null,
    // Who is signed in, for the header. While null, a row opens the switcher instead.
    activeProfile: Profile? = null,
) {
    var confirmSignOut by rememberSaveable { mutableStateOf(false) }
    val serverRegistry: ServerRegistry = koinInject()
    val activeServer by serverRegistry.activeEntry.collectAsState()
    val activeAccount by serverRegistry.activeAccount.collectAsState()
    val accounts by serverRegistry.accounts.collectAsState()
    val openSwitcher = LocalProfileSwitcher.current
    // The switcher opens once the menu has gone.
    var opensSwitcher by remember { mutableStateOf(false) }
    val switchProfileOrAccount = {
        opensSwitcher = true
        onDismissRequest()
    }
    // The username only tells accounts apart when the server has more than one (spec §4.3).
    val username = activeAccount?.username?.takeIf { name ->
        name.isNotBlank() && accounts.count { it.serverId == activeServer?.id } > 1
    }

    val switchLabel = stringResource(CommonR.string.menu_profileMenu_switchProfileOrAccount)
    val openCalendar = LocalOpenCalendar.current
    val hasFeatureGroup = openCalendar != null || onRequestsClick != null || onWatchPartyClick != null

    SiloDropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismissRequest,
        modifier = Modifier.widthIn(min = 300.dp),
        onClosed = {
            if (opensSwitcher) openSwitcher()
            opensSwitcher = false
        },
    ) {
        if (activeProfile != null) {
            SiloMenuHeader(
                title = activeProfile.name,
                detail = activeServer?.let { server -> listOfNotNull(server.displayName, username).joinToString(" · ") },
                onClick = switchProfileOrAccount,
                onClickLabel = switchLabel,
                leading = {
                    ProfileAvatar(avatar = activeProfile.avatarRef(), name = activeProfile.name, size = ProfileMenuAvatarSize)
                },
            )
        } else {
            SiloMenuItem(
                label = switchLabel,
                icon = Icons.Outlined.People,
                iconWidth = ProfileMenuAvatarSize,
                onClick = switchProfileOrAccount,
            )
        }
        SiloMenuDivider()
        if (openCalendar != null) {
            SiloMenuItem(
                label = stringResource(CommonR.string.topBar_calendar),
                icon = Icons.Outlined.CalendarMonth,
                iconWidth = ProfileMenuAvatarSize,
                onClick = {
                    onDismissRequest()
                    openCalendar()
                },
            )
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
