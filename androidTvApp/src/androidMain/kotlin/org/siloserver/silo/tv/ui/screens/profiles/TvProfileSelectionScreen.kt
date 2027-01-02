package org.siloserver.silo.tv.ui.screens.profiles

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Logout
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.ManageAccounts
import androidx.compose.material.icons.outlined.PersonAdd
import androidx.compose.material.icons.outlined.SwitchAccount
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import org.koin.compose.viewmodel.koinViewModel
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.stringResourceWithNames
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.common.ui.marquee.MarqueeColors
import org.siloserver.silo.common.ui.marquee.MarqueeProfileAvatar
import org.siloserver.silo.common.ui.marquee.MarqueeScene
import org.siloserver.silo.common.ui.marquee.MarqueeScrim
import org.siloserver.silo.common.ui.marquee.MarqueeScrimStyle
import org.siloserver.silo.common.ui.marquee.ProfileTilePalette
import org.siloserver.silo.common.ui.marquee.rememberReduceMotion
import org.siloserver.silo.model.profile.Profile
import org.siloserver.silo.tv.ui.components.TvDialog
import org.siloserver.silo.tv.ui.components.TvDialogAction
import org.siloserver.silo.tv.ui.components.TvDialogActionStyle
import org.siloserver.silo.tv.ui.components.TvChoice
import org.siloserver.silo.tv.ui.components.TvChoiceSheet
import org.siloserver.silo.tv.ui.components.TvErrorScreen
import org.siloserver.silo.tv.ui.components.TvLoadingScreen
import org.siloserver.silo.tv.ui.components.TvPinEntryDialog
import org.siloserver.silo.tv.ui.components.TvSignOutDialog
import org.siloserver.silo.tv.ui.components.marquee.TvMarqueeButton
import org.siloserver.silo.tv.ui.components.marquee.TvMarqueeButtonKind
import org.siloserver.silo.tv.ui.components.marquee.rememberTvActiveServer
import org.siloserver.silo.tv.ui.focus.TvFocusTargetState
import org.siloserver.silo.tv.ui.focus.TvFrameRelocationMaxAttempts
import org.siloserver.silo.tv.ui.focus.TvObservedFocusResult
import org.siloserver.silo.tv.ui.focus.requestFocusUntilObserved
import org.siloserver.silo.tv.ui.focus.tvProfileFocusTarget

/** Six avatars and their gaps fit the 870dp safe width. */
private const val ProfileGridColumns = 6
private val ProfileAvatarSize = 110.dp
private val ProfileColumnWidth = 128.dp
private val ProfileColumnGap = 14.dp
private val PickerVerticalPadding = 30.dp

/** Focus key of the Add tile; profile tiles use their profile ID. */
private const val AddTileKey = "add"

/**
 * "Who's watching?" on Android TV (silo-apple `ProfileSelectionView` on
 * tvOS): round avatars centered over the brand light, "Signed in as", and
 * the utilities (manage, change account, sign out) small and below the
 * people. A PIN prompt opens full screen over the same light, tinted with
 * that person's color.
 *
 * It shows the open account's profiles only (owner decision 2026-11-02,
 * Roku spec §7.5), then Add, which asks whether to add a profile, an account
 * or a server. Other accounts and servers are on Change Account.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun TvProfileSelectionScreen(
    onProfileSelected: () -> Unit,
    onAddProfile: () -> Unit = {},
    onEditProfile: (String) -> Unit = {},
    /** Change Account; a server ID starts it on that server's "Add an account". */
    onChangeAccount: (addAccountOn: String?) -> Unit = {},
    onAddServer: () -> Unit = {},
    /** No account is open, so there is nothing to pick: go to the account root. */
    onNoAccountOpen: () -> Unit = {},
    onSignOut: (removeServer: Boolean) -> Unit = {},
    viewModel: TvProfileSelectionViewModel = koinViewModel(),
) {
    val state by viewModel.uiState.collectAsState()
    rememberTvActiveServer()

    // Reload on resume so a profile created/edited on a pushed screen is
    // reflected when we return (the VM otherwise only loads in init).
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) viewModel.loadProfiles()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // One requester per profile ID; see the anchoring effect below.
    val tileFocusRequesters = remember { mutableMapOf<String, FocusRequester>() }
    var focusedTile by remember { mutableStateOf<String?>(null) }
    // The tile that opened the edit or new-profile page. Saved: this screen
    // leaves the composition while that page shows.
    var pageOpenedBy by rememberSaveable { mutableStateOf<String?>(null) }
    // Closing a PIN prompt puts focus back on the profile that opened it,
    // not the first one.
    var pinOpenedBy by remember { mutableStateOf<String?>(null) }
    var showSignOutDialog by remember { mutableStateOf(false) }

    // Which tile's Delete button has focus. A position, because deleting a
    // profile leaves focus on the button of the one that took its place.
    var focusedDelete by remember { mutableStateOf<Int?>(null) }
    // Back leaves manage mode, as Done does. The PIN pad and the dialogs are
    // their own windows and take Back first.
    BackHandler(enabled = state.isManageMode) {
        // The Delete buttons go away with manage mode, so hand their focus to
        // the profile above.
        val profile = focusedDelete?.let(state.profiles::getOrNull)
        if (profile != null) tileFocusRequesters[profile.id]?.requestFocus()
        viewModel.toggleManageMode()
    }

    LaunchedEffect(state.pinProfile?.id) {
        val opened = state.pinProfile?.id
        if (opened != null) {
            pinOpenedBy = opened
            return@LaunchedEffect
        }
        val returnTo = pinOpenedBy ?: return@LaunchedEffect
        pinOpenedBy = null
        requestFocusUntilObserved(
            maxAttempts = TvFrameRelocationMaxAttempts,
            awaitAttempt = { withFrameNanos { } },
            requestFocus = { tileFocusRequesters[returnTo]?.requestFocus() ?: false },
            isFocused = { focusedTile == returnTo },
        )
    }

    LaunchedEffect(Unit) { MarqueeScene.focus = MarqueeScene.Focus.Profiles }
    LaunchedEffect(state.pinProfile?.id) {
        MarqueeScene.personalTint = state.pinProfile?.id?.let(ProfileTilePalette::tint)
    }
    DisposableEffect(Unit) { onDispose { MarqueeScene.personalTint = null } }

    LaunchedEffect(state.openAddProfile) {
        if (state.openAddProfile) {
            pageOpenedBy = AddTileKey
            viewModel.onAddProfileConsumed()
            onAddProfile()
        }
    }

    LaunchedEffect(state.selectedProfileId) {
        if (state.selectedProfileId != null) {
            viewModel.onSelectionConsumed()
            onProfileSelected()
        }
    }

    LaunchedEffect(state.navigation) {
        val navigation = state.navigation ?: return@LaunchedEffect
        viewModel.onNavigationConsumed()
        when (navigation) {
            is TvPickerNavigation.ChangeAccount -> onChangeAccount(navigation.addAccountOn)
            TvPickerNavigation.AddServer -> onAddServer()
            TvPickerNavigation.NoAccountOpen -> onNoAccountOpen()
        }
    }

    when {
        // Gate the full-screen spinner on an empty grid (true first load).
        // An ON_RESUME reload sets isLoading=true too; showing the spinner
        // then would unmount the existing grid and warp/lose focus, so
        // stale-while-revalidate — keep the grid up during a refresh, like
        // the error branch already does.
        state.isLoading && state.profiles.isEmpty() -> TvLoadingScreen()
        // A one-profile household opening straight after sign-in: nothing to
        // pick, and nothing hidden left for the remote to press.
        state.openingOnlyProfile -> MarqueeScrim(MarqueeScrimStyle.Ambient)
        state.error != null && state.profiles.isEmpty() -> PickerError(
            message = state.error!!.text(),
            onRetry = viewModel::loadProfiles,
            onChangeAccount = viewModel::onChangeAccount,
            onSignOut = { showSignOutDialog = true },
        )
        else -> {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    // Hidden behind the PIN prompt.
                    .alpha(if (state.pinProfile != null) 0f else 1f),
            ) {
                MarqueeScrim(MarqueeScrimStyle.Ambient)
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(vertical = PickerVerticalPadding),
                ) {
                    val multipleRows = state.profiles.size + 1 > ProfileGridColumns
                    if (!multipleRows) Spacer(Modifier.weight(1f))
                    Text(
                        text = stringResource(CommonR.string.profiles_headline),
                        fontSize = 32.sp,
                        fontWeight = FontWeight.ExtraBold,
                        letterSpacing = (-0.8).sp,
                        color = MarqueeColors.Ink,
                        maxLines = 1,
                    )
                    // Keeps its height while the account loads so the picker doesn't shift.
                    Text(
                        text = state.accountName?.let { stringResourceWithNames(CommonR.string.profiles_signedInAs, it) } ?: " ",
                        fontSize = 14.sp,
                        color = MarqueeColors.InkSecondary,
                        maxLines = 1,
                        modifier = Modifier.padding(top = 7.dp),
                    )

                    Spacer(modifier = Modifier.height(if (multipleRows) 12.dp else 36.dp))

                    // The screen reloads on every resume, so re-anchoring on
                    // the first tile overrode the viewer's position on every
                    // return. Keep a requester per profile ID and move focus
                    // only where tvProfileFocusTarget says it belongs.
                    var previousProfileIds by remember { mutableStateOf(emptyList<String>()) }
                    var hasAnchored by remember { mutableStateOf(false) }
                    val profileIds = state.profiles.map { it.id }
                    // A new profile takes the Add tile's place, which drops
                    // Add's focus. Read here, before that happens.
                    val addHadFocus = remember(profileIds) { focusedTile == AddTileKey }

                    LaunchedEffect(profileIds) {
                        // Where focus fell when Add lost it; not the viewer's move.
                        val fellTo = if (addHadFocus) focusedTile else null
                        val target = if (addHadFocus || (!hasAnchored && pageOpenedBy == AddTileKey)) {
                            AddTileKey
                        } else {
                            tvProfileFocusTarget(
                                previousIds = previousProfileIds,
                                currentIds = profileIds,
                                focusedId = focusedTile?.takeUnless { it == AddTileKey },
                                hasMaterialized = hasAnchored,
                                initialIds = listOfNotNull(pageOpenedBy, state.lastUsedProfileId),
                            )
                        }
                        previousProfileIds = profileIds
                        // Requesters are keyed by ID, so a deleted profile's
                        // would otherwise be retained for the screen's lifetime.
                        tileFocusRequesters.keys.retainAll(profileIds.toSet() + AddTileKey)
                        if (target == null) return@LaunchedEffect
                        // Placement can trail the data by a frame or two.
                        val result = requestFocusUntilObserved(
                            maxAttempts = TvFrameRelocationMaxAttempts,
                            awaitAttempt = { withFrameNanos { } },
                            requestFocus = {
                                tileFocusRequesters[target]?.requestFocus() ?: false
                            },
                            isFocused = { focusedTile == target },
                            targetState = {
                                // The viewer moved to another tile themselves
                                // while we were retrying. Stop chasing rather
                                // than fight them for the rest of the budget.
                                val focused = focusedTile
                                if (focused != null && focused != target && focused != fellTo) {
                                    TvFocusTargetState.Disposed
                                } else {
                                    TvFocusTargetState.Ready
                                }
                            },
                        )
                        // Only a landed anchor counts. Setting this up front
                        // meant a second list arriving mid-retry cancelled the
                        // first pass and left the replacement believing the
                        // screen was already anchored, so it never anchored.
                        if (result == TvObservedFocusResult.Focused) {
                            hasAnchored = true
                            pageOpenedBy = null
                        }
                    }
                    ProfileTileGrid(
                        modifier = if (multipleRows) Modifier.weight(1f) else Modifier,
                        profiles = state.profiles,
                        lastUsedId = state.lastUsedProfileId,
                        isManageMode = state.isManageMode,
                        focusRequesterFor = { id -> tileFocusRequesters.getOrPut(id) { FocusRequester() } },
                        onTileFocused = { focusedTile = it },
                        onProfileSelected = viewModel::onProfileSelected,
                        onEditProfile = {
                            pageOpenedBy = it.id
                            onEditProfile(it.id)
                        },
                        onDeleteProfile = viewModel::requestDelete,
                        onDeleteFocusChanged = { index, focused ->
                            when {
                                focused -> focusedDelete = index
                                focusedDelete == index -> focusedDelete = null
                            }
                        },
                        onAdd = viewModel::onAddSelected,
                    )

                    if (state.error != null) {
                        Text(
                            text = state.error!!.text(),
                            fontSize = 14.sp,
                            color = MarqueeColors.Error,
                            modifier = Modifier.padding(top = 18.dp),
                        )
                    }
                    if (multipleRows) Spacer(Modifier.height(12.dp)) else Spacer(Modifier.weight(1f))
                    PickerFooter(
                        onChangeAccount = viewModel::onChangeAccount,
                        onSignOut = { showSignOutDialog = true },
                    ) {
                        if (state.canManageProfiles) {
                            TvMarqueeButton(
                                text = stringResource(if (state.isManageMode) CommonR.string.common_done else CommonR.string.profiles_manage),
                                onClick = viewModel::toggleManageMode,
                                kind = TvMarqueeButtonKind.Glass,
                                compact = true,
                                icon = if (state.isManageMode) null else Icons.Outlined.ManageAccounts,
                            )
                        }
                    }
                }
            }
        }
    }

    if (showSignOutDialog) {
        TvSignOutDialog(
            onSignOut = { removeServer ->
                showSignOutDialog = false
                onSignOut(removeServer)
            },
            onDismiss = { showSignOutDialog = false },
        )
    }

    // Add: a profile on this account (when the household has a primary to
    // manage it), another account, or another server.
    if (state.showAddChoice) {
        TvChoiceSheet(
            title = stringResource(CommonR.string.profiles_addChoice_title),
            choices = listOfNotNull(
                TvChoice(
                    key = "profile",
                    title = stringResource(CommonR.string.profiles_addChoice_profile),
                    detail = stringResource(CommonR.string.profiles_addChoice_profileDetail),
                    icon = Icons.Filled.Add,
                    onClick = viewModel::onAddProfileChosen,
                ).takeIf { state.canManageProfiles },
                TvChoice(
                    key = "account",
                    title = stringResource(CommonR.string.profiles_addChoice_account),
                    detail = stringResource(CommonR.string.profiles_addChoice_accountDetail),
                    icon = Icons.Outlined.PersonAdd,
                    onClick = viewModel::onAddAccountChosen,
                ),
                TvChoice(
                    key = "server",
                    title = stringResource(CommonR.string.profiles_addChoice_server),
                    detail = stringResource(CommonR.string.profiles_addChoice_serverDetailTv),
                    icon = Icons.Outlined.Dns,
                    onClick = viewModel::onAddServerChosen,
                ),
            ),
            onDismiss = viewModel::onAddChoiceDismissed,
        )
    }

    // PIN entry — shown when a PIN-protected profile is selected, or for the
    // primary profile's PIN before manage mode.
    val pinProfile = state.pinProfile
    if (pinProfile != null) {
        TvPinEntryDialog(
            profile = pinProfile,
            errorMessage = state.pinError?.text(),
            isVerifying = state.isVerifyingPin,
            prompt = stringResource(if (state.pinForManagement) CommonR.string.pin_prompt_manage else CommonR.string.pin_prompt),
            onPinEntered = viewModel::onPinEntered,
            onDismiss = { viewModel.onPinDialogDismissed() },
        )
    }

    // A new TV offers to open the first profile picked automatically, worded
    // and laid out like Apple TV's alert: Ask Every Time, then Remember, with
    // focus on Remember. Back answers Ask Every Time.
    val rememberOffer = state.rememberOffer
    if (rememberOffer != null) {
        TvDialog(
            title = stringResourceWithNames(CommonR.string.launch_offer_title, rememberOffer.name),
            message = stringResource(CommonR.string.profiles_rememberOffer_body),
            onDismissRequest = { viewModel.answerRememberOffer(remember = false) },
            actions = listOf(
                TvDialogAction(label = stringResource(CommonR.string.launch_offer_ask), onClick = { viewModel.answerRememberOffer(remember = false) }),
                TvDialogAction(
                    label = stringResource(CommonR.string.launch_offer_remember),
                    onClick = { viewModel.answerRememberOffer(remember = true) },
                    style = TvDialogActionStyle.Primary,
                ),
            ),
            initialFocusIndex = 1,
        )
    }

    // Delete confirmation, laid out like Apple TV's alert. Focus starts on
    // Cancel, as for Remove server: a second press of Select must not delete
    // the profile and its history.
    val deleteCandidate = state.deleteCandidate
    if (deleteCandidate != null) {
        TvDialog(
            title = stringResourceWithNames(CommonR.string.profiles_delete_confirmTitle, deleteCandidate.name),
            message = stringResource(CommonR.string.profiles_delete_body),
            onDismissRequest = viewModel::dismissDelete,
            actions = listOf(
                TvDialogAction(label = stringResource(CommonR.string.common_cancel), onClick = viewModel::dismissDelete),
                TvDialogAction(
                    label = stringResource(CommonR.string.profiles_delete_option),
                    onClick = viewModel::confirmDelete,
                    style = TvDialogActionStyle.Destructive,
                ),
            ),
            glass = true,
        )
    }
}

/**
 * No profiles could be loaded. A server that is down, or an account whose
 * password must be reset elsewhere, can stay this way, so the ways to another
 * account stay too. Focus starts on Change account, as on Apple TV.
 */
@Composable
private fun PickerError(
    message: String,
    onRetry: () -> Unit,
    onChangeAccount: () -> Unit,
    onSignOut: () -> Unit,
) {
    val changeAccountFocus = remember { FocusRequester() }
    var footerFocused by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        requestFocusUntilObserved(
            maxAttempts = TvFrameRelocationMaxAttempts,
            awaitAttempt = { withFrameNanos { } },
            requestFocus = { changeAccountFocus.requestFocus() },
            isFocused = { footerFocused },
        )
    }
    Column(modifier = Modifier.fillMaxSize().padding(bottom = PickerVerticalPadding)) {
        TvErrorScreen(message = message, onRetry = onRetry, modifier = Modifier.weight(1f))
        PickerFooter(
            onChangeAccount = onChangeAccount,
            onSignOut = onSignOut,
            modifier = Modifier.onFocusChanged { footerFocused = it.hasFocus },
            changeAccountFocus = changeAccountFocus,
        )
    }
}

/**
 * Change account and Sign out, under the profiles or the error that replaces
 * them. Full width, so Down from any avatar column finds the row.
 */
@Composable
private fun PickerFooter(
    onChangeAccount: () -> Unit,
    onSignOut: () -> Unit,
    modifier: Modifier = Modifier,
    changeAccountFocus: FocusRequester? = null,
    /** Shown first. */
    manage: @Composable () -> Unit = {},
) {
    Row(
        modifier = modifier.fillMaxWidth().focusGroup(),
        horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
    ) {
        manage()
        // Where "Change server" was: other accounts and servers.
        TvMarqueeButton(
            text = stringResource(CommonR.string.profiles_changeAccount),
            onClick = onChangeAccount,
            kind = TvMarqueeButtonKind.Glass,
            compact = true,
            icon = Icons.Outlined.SwitchAccount,
            focusRequester = changeAccountFocus,
        )
        TvMarqueeButton(
            text = stringResource(CommonR.string.common_signOut),
            onClick = onSignOut,
            kind = TvMarqueeButtonKind.Glass,
            compact = true,
            icon = Icons.AutoMirrored.Outlined.Logout,
        )
    }
}

/**
 * How far a focused tile's name drops to clear the enlarged avatar and its
 * ring. Drawn as an offset, so the tile keeps its height and no row moves.
 */
private val FocusedNameDrop = 9.dp

private fun Modifier.focusedNameDrop(focused: Boolean): Modifier =
    offset(y = if (focused) FocusedNameDrop else 0.dp)

/** The open account's profiles, up to six columns, then Add. */
@Composable
private fun ProfileTileGrid(
    modifier: Modifier,
    profiles: List<Profile>,
    lastUsedId: String?,
    isManageMode: Boolean,
    focusRequesterFor: (String) -> FocusRequester,
    // A profile ID or AddTileKey; null once focus left the grid. Restoration
    // must not re-request a profile's tile unless one owns focus.
    onTileFocused: (String?) -> Unit,
    onProfileSelected: (Profile) -> Unit,
    onEditProfile: (Profile) -> Unit,
    onDeleteProfile: (Profile) -> Unit,
    onDeleteFocusChanged: (index: Int, focused: Boolean) -> Unit,
    onAdd: () -> Unit,
) {
    val itemCount = profiles.size + 1
    val rowCount = (itemCount + ProfileGridColumns - 1) / ProfileGridColumns
    // A scrolling viewport clips the focus animation. Reserve space inside
    // that viewport for the enlarged avatar and ring at both ends. That also
    // holds the last row's name drop, which a single row reserves by itself.
    val scrolling = if (rowCount > 1) {
        Modifier.verticalScroll(rememberScrollState()).padding(vertical = 20.dp)
    } else Modifier.padding(bottom = FocusedNameDrop)
    Column(
        modifier = modifier
            .then(scrolling)
            .focusGroup()
            .onFocusChanged { if (!it.hasFocus) onTileFocused(null) },
        verticalArrangement = Arrangement.spacedBy(30.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        repeat(rowCount) { rowIndex ->
            val firstItemIndex = rowIndex * ProfileGridColumns
            val itemsInRow = minOf(ProfileGridColumns, itemCount - firstItemIndex)
            Row(
                horizontalArrangement = Arrangement.spacedBy(ProfileColumnGap),
                verticalAlignment = Alignment.Top,
            ) {
                repeat(itemsInRow) { columnIndex ->
                    val itemIndex = firstItemIndex + columnIndex
                    Box(modifier = Modifier.width(ProfileColumnWidth), contentAlignment = Alignment.TopCenter) {
                        if (itemIndex < profiles.size) {
                            val profile = profiles[itemIndex]
                            TvProfileTile(
                                profile = profile,
                                isLastUsed = profile.id == lastUsedId,
                                manageMode = isManageMode,
                                onClick = {
                                    if (isManageMode) onEditProfile(profile) else onProfileSelected(profile)
                                },
                                onDelete = { onDeleteProfile(profile) },
                                onDeleteFocusChanged = { onDeleteFocusChanged(itemIndex, it) },
                                modifier = Modifier
                                    .focusRequester(focusRequesterFor(profile.id))
                                    .onFocusChanged { if (it.isFocused) onTileFocused(profile.id) },
                            )
                        } else {
                            TvAddTile(
                                // Manage mode adds a profile to this account, as before.
                                label = stringResource(if (isManageMode) CommonR.string.profiles_addProfile else CommonR.string.profiles_add),
                                onClick = onAdd,
                                modifier = Modifier
                                    .focusRequester(focusRequesterFor(AddTileKey))
                                    .onFocusChanged { if (it.isFocused) onTileFocused(AddTileKey) },
                            )
                        }
                    }
                }
            }
        }
    }
}

/** A white ring around a focused avatar, drawn outside it. */
private fun Modifier.focusRing(focused: Boolean): Modifier = drawBehind {
    if (focused) {
        drawCircle(
            color = MarqueeColors.Ink,
            radius = size.minDimension / 2f + 6.dp.toPx(),
            center = Offset(size.width / 2f, size.height / 2f),
            style = Stroke(width = 3.dp.toPx()),
        )
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun TvProfileTile(
    profile: Profile,
    isLastUsed: Boolean,
    manageMode: Boolean,
    onClick: () -> Unit,
    onDelete: () -> Unit,
    onDeleteFocusChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    var focused by remember { mutableStateOf(false) }
    val reduceMotion = rememberReduceMotion()
    val scale by animateFloatAsState(if (focused && !reduceMotion) 1.12f else 1f, label = "tvProfileTileScale")
    val lastUsed = stringResource(CommonR.string.profiles_tile_lastUsed)
    val pinProtected = stringResource(CommonR.string.profiles_pinProtected)
    val kidsProfile = stringResource(CommonR.string.profiles_kidsProfile)
    val editing = stringResource(CommonR.string.profiles_tile_edit)
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            modifier = modifier
                .onFocusChanged { focused = it.isFocused }
                .clickable(
                    role = Role.Button,
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onClick,
                )
                .semantics {
                    contentDescription = profile.name
                    stateDescription = listOfNotNull(
                        lastUsed.takeIf { isLastUsed },
                        pinProtected.takeIf { profile.hasPin },
                        kidsProfile.takeIf { profile.isChild },
                        editing.takeIf { manageMode },
                    ).joinToString(", ")
                }
                .graphicsLayer { scaleX = scale; scaleY = scale }
                .shadow(if (focused) 18.dp else 0.dp, CircleShape, clip = false)
                .focusRing(focused),
        ) {
            MarqueeProfileAvatar(
                profile,
                size = ProfileAvatarSize,
                baseSize = 92.dp,
                modifier = Modifier.alpha(if (manageMode) 0.6f else 1f),
            )
            if (manageMode) {
                // Pencil: the tile edits instead of selects.
                Box(Modifier.size(ProfileAvatarSize), contentAlignment = Alignment.Center) {
                    Icon(Icons.Filled.Edit, contentDescription = null, tint = Color.White, modifier = Modifier.size(30.dp))
                }
            }
        }
        Column(
            modifier = Modifier.focusedNameDrop(focused),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = profile.name,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (focused) MarqueeColors.Ink else MarqueeColors.InkSecondary,
                // Two centered lines, so names that share a beginning stay apart.
                // Manage mode adds a Delete button under each name, and two full
                // rows of two-line names plus those buttons push the footer (Done,
                // Change account, Sign out) off a 540 dp screen.
                maxLines = if (manageMode) 1 else 2,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 13.dp),
            )
            // Not in manage mode, where the Delete buttons need the room.
            if (isLastUsed && !manageMode) {
                Text(
                    text = lastUsed,
                    fontSize = 12.sp,
                    color = MarqueeColors.InkTertiary,
                    maxLines = 1,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
            // The server never deletes the primary profile (409
            // primary_profile_protected), so don't offer it.
            if (manageMode && !profile.isPrimary) {
                TvMarqueeButton(
                    text = stringResource(CommonR.string.profiles_delete_action),
                    onClick = onDelete,
                    kind = TvMarqueeButtonKind.Plain,
                    compact = true,
                    icon = Icons.Filled.Delete,
                    modifier = Modifier
                        .padding(top = 4.dp)
                        .onFocusChanged { onDeleteFocusChanged(it.hasFocus) },
                )
            }
        }
    }
}

/** The dashed round Add tile after the profiles. */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun TvAddTile(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var focused by remember { mutableStateOf(false) }
    val reduceMotion = rememberReduceMotion()
    val scale by animateFloatAsState(if (focused && !reduceMotion) 1.12f else 1f, label = "tvActionTileScale")
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            modifier = modifier
                .onFocusChanged { focused = it.isFocused }
                .clickable(
                    role = Role.Button,
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onClick,
                )
                .semantics { contentDescription = label }
                .graphicsLayer { scaleX = scale; scaleY = scale }
                .focusRing(focused)
                .size(ProfileAvatarSize)
                .background(Color.White.copy(alpha = if (focused) 0.14f else 0f), CircleShape)
                .drawBehind {
                    val stroke = 2.dp.toPx()
                    drawCircle(
                        color = Color.White.copy(alpha = if (focused) 0.7f else 0.25f),
                        radius = size.minDimension / 2f - stroke / 2f,
                        style = Stroke(width = stroke, pathEffect = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 5.dp.toPx()))),
                    )
                },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                Icons.Filled.Add,
                contentDescription = null,
                tint = MarqueeColors.Ink.copy(alpha = if (focused) 1f else 0.4f),
                modifier = Modifier.size(ProfileAvatarSize * 0.3f),
            )
        }
        Text(
            text = label,
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
            color = MarqueeColors.Ink.copy(alpha = if (focused) 1f else 0.62f),
            modifier = Modifier.focusedNameDrop(focused).padding(top = 13.dp),
        )
    }
}
