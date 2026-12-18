package org.siloserver.silo.android.ui.components

import org.siloserver.silo.android.ui.theme.SiloAccent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Logout
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.CollectionsBookmark
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Inbox
import androidx.compose.material.icons.rounded.People
import androidx.compose.material.icons.rounded.PersonAdd
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.SwitchAccount
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.produceState
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.koin.compose.koinInject
import org.siloserver.silo.android.ui.navigation.LocalAddProfile
import org.siloserver.silo.android.ui.navigation.LocalPersonalLibraryNavigation
import org.siloserver.silo.android.ui.navigation.PersonalLibraryNavigation
import org.siloserver.silo.android.ui.navigation.PhonePersonalLibraryDestinations
import org.siloserver.silo.android.ui.screens.profiles.ProfileAvatar
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.ui.components.avatarRef
import org.siloserver.silo.common.ui.marquee.ServerBranding
import org.siloserver.silo.model.profile.Profile
import org.siloserver.silo.model.server.ProfileMenuRow
import org.siloserver.silo.model.server.profileMenuRow
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.network.TokenManager

/**
 * The profile-avatar dropdown, in one place.
 *
 * Home, Libraries and the shared top bar each paint their own avatar button —
 * a chip on the floating bar, a bare 40dp target on the two screens that own
 * their chrome — but the menu behind all three was the same six items copied
 * three times, which is how "Switch Profile" survived the move to sentence
 * case in three files at once. The anchors stay where they are; the menu is
 * this.
 *
 * Item order and gating are unchanged. A null [onRequestsClick] is a server
 * with `requests_enabled` off, and a null [onWatchPartyClick] is the
 * Settings → Experimental → Watch Party gate; neither is ever shown unconditionally, and
 * nothing new was added. Reading/ebooks are phone-only and reached from
 * Libraries, and Requests keeps its two entry points (this menu and search).
 *
 * Sign out is gated by [SignOutConfirmDialog] — the same dialog the settings
 * Account card raises, so the confirmation does not depend on the route taken.
 * It signs out of the active account only (multi-account spec §4.3). Switch
 * profile opens the open account's picker; Change account (in Switch
 * Server's old place) lists every saved server's accounts.
 *
 * The profile row follows the open account ([profileMenuRow]): Switch profile
 * while it has several profiles; Add profile while it has one and room for
 * another, since there is nothing to switch to; no row while it has one and
 * its limit is one. Change account is always there.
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
    personalLibrary: PersonalLibraryNavigation = LocalPersonalLibraryNavigation.current,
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

    // Whether anything sits above the account actions.
    //
    // The menu carries exactly one hairline, and this is what decides whether
    // it is drawn at all. A settings card rules every row but its first and
    // separates *groups* by being a different card; a single popup cannot be
    // two cards, so ruling every row here would spend the same line on both
    // jobs and the feature/account split would stop reading as a split. The
    // old menu drew its divider unconditionally, so a server with requests
    // disabled opened onto a stray rule above its first item.
    val hasFeatureGroup = onRequestsClick != null || onWatchPartyClick != null

    SiloDropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismissRequest,
    ) {
        if (activeProfile != null) {
            SiloMenuHeader(
                title = activeProfile.name,
                detail = activeServer?.let { server ->
                    listOfNotNull(username, server.displayName, ServerBranding.hostLabel(server.url))
                        .distinct()
                        .joinToString(" · ")
                },
                leading = {
                    ProfileAvatar(avatar = activeProfile.avatarRef(), name = activeProfile.name, size = 40.dp)
                },
            )
            SiloMenuDivider()
        }
        // Personal library shortcuts (moved out of Settings so every list stays 1-tap reachable).
        SiloMenuItem(
            label = stringResource(CommonR.string.menu_watchlist),
            icon = Icons.Rounded.Bookmark,
            onClick = {
                onDismissRequest()
                PhonePersonalLibraryDestinations.dispatch(PhonePersonalLibraryDestinations.Entry.Watchlist, personalLibrary)
            },
        )
        SiloMenuItem(
            label = stringResource(CommonR.string.menu_favorites),
            icon = Icons.Rounded.Favorite,
            onClick = {
                onDismissRequest()
                PhonePersonalLibraryDestinations.dispatch(PhonePersonalLibraryDestinations.Entry.Favorites, personalLibrary)
            },
        )
        SiloMenuItem(
            label = stringResource(CommonR.string.settings_overview_watchHistory),
            icon = Icons.Rounded.History,
            onClick = {
                onDismissRequest()
                PhonePersonalLibraryDestinations.dispatch(PhonePersonalLibraryDestinations.Entry.History, personalLibrary)
            },
        )
        SiloMenuItem(
            label = stringResource(CommonR.string.library_collections),
            icon = Icons.Rounded.CollectionsBookmark,
            onClick = {
                onDismissRequest()
                PhonePersonalLibraryDestinations.dispatch(PhonePersonalLibraryDestinations.Entry.Collections, personalLibrary)
            },
        )
        if (onRequestsClick != null) {
            SiloMenuItem(
                label = stringResource(CommonR.string.menu_requests),
                icon = Icons.Rounded.Inbox,
                iconTint = SiloAccent.Mint,
                showDivider = true,
                onClick = {
                    onDismissRequest()
                    onRequestsClick()
                },
            )
        }
        if (onWatchPartyClick != null) {
            SiloMenuItem(
                label = stringResource(CommonR.string.menu_profileMenu_watchParty),
                icon = Icons.Rounded.Groups,
                iconTint = SiloAccent.Violet,
                showDivider = onRequestsClick == null,
                onClick = {
                    onDismissRequest()
                    onWatchPartyClick()
                },
            )
        }
        SiloMenuItem(
            label = stringResource(CommonR.string.menu_settings),
            icon = Icons.Rounded.Settings,
            showDivider = true,
            onClick = {
                onDismissRequest()
                onSettingsClick()
            },
        )
        when (profileRow) {
            ProfileMenuRow.SwitchProfile -> SiloMenuItem(
                label = stringResource(CommonR.string.menu_profileMenu_switchProfile),
                icon = Icons.Rounded.People,
                iconTint = SiloAccent.Mint,
                onClick = {
                    onDismissRequest()
                    onSwitchProfileClick()
                },
            )
            // Sentence case, as this menu's other rows; TV uses menu_addProfile.
            ProfileMenuRow.AddProfile -> SiloMenuItem(
                label = stringResource(CommonR.string.profiles_addProfile),
                icon = Icons.Rounded.PersonAdd,
                iconTint = SiloAccent.Mint,
                onClick = {
                    onDismissRequest()
                    addProfile()
                },
            )
            ProfileMenuRow.None -> Unit
        }
        SiloMenuItem(
            label = stringResource(CommonR.string.changeAccount_menu),
            icon = Icons.Rounded.SwitchAccount,
            iconTint = SiloAccent.Amber,
            onClick = {
                onDismissRequest()
                onChangeAccountClick()
            },
        )
        SiloMenuItem(
            label = stringResource(CommonR.string.common_signOut),
            icon = Icons.AutoMirrored.Rounded.Logout,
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
