package org.siloserver.silo.android.ui.screens.settings

import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.selection.selectable
import org.siloserver.silo.android.ui.theme.SiloAccent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowCircleDown
import androidx.compose.material.icons.filled.Dashboard
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.sp
import org.koin.compose.viewmodel.koinViewModel
import org.siloserver.silo.android.ui.components.SignOutConfirmDialog
import org.siloserver.silo.android.ui.components.SiloTopBar
import org.siloserver.silo.android.ui.screens.downloads.DownloadsViewModel
import org.siloserver.silo.android.ui.screens.settings.diagnostics.DiagnosticsViewModel
import org.siloserver.silo.android.ui.theme.SettingsDimens
import org.siloserver.silo.android.ui.theme.SettingsTextStyles
import org.siloserver.silo.android.ui.theme.SiloOnSurface
import org.siloserver.silo.android.ui.theme.SiloSecondaryText
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.stringResourceWithNames
import org.siloserver.silo.common.ui.settings.SettingsAcknowledgements
import org.siloserver.silo.common.ui.settings.TheatreGlassColors
import org.siloserver.silo.common.ui.settings.theatreGlassCanvas

/** Silo's privacy policy URL, kept here for Diagnostics / About compatibility. */
internal const val SILO_PRIVACY_POLICY_URL = SettingsAcknowledgements.PRIVACY_POLICY_URL

/**
 * The 7 unified Android Phone & Tablet Settings categories.
 * `Downloads` is capability-gated and hidden when unavailable with no local items.
 */
enum class MobileSettingsCategory(
    @StringRes val titleRes: Int,
    @StringRes val subtitleRes: Int,
    val icon: ImageVector,
    val accent: Color,
) {
    General(
        titleRes = CommonR.string.settings_category_general,
        subtitleRes = CommonR.string.settings_category_generalSubtitle,
        icon = Icons.Filled.Tune,
        accent = SiloAccent.Blue,
    ),
    Appearance(
        titleRes = CommonR.string.settings_category_appearance,
        subtitleRes = CommonR.string.settings_category_appearanceSubtitle,
        icon = Icons.Filled.Dashboard,
        accent = SiloAccent.Violet,
    ),
    Playback(
        titleRes = CommonR.string.settings_category_playback,
        subtitleRes = CommonR.string.settings_category_playbackSubtitle,
        icon = Icons.Filled.PlayArrow,
        accent = SiloAccent.Blue,
    ),
    Subtitles(
        titleRes = CommonR.string.settings_category_subtitles,
        subtitleRes = CommonR.string.settings_category_subtitlesSubtitle,
        icon = Icons.Filled.Subtitles,
        accent = SiloAccent.Rose,
    ),
    Downloads(
        titleRes = CommonR.string.settings_category_downloads,
        subtitleRes = CommonR.string.settings_category_downloadsSubtitle,
        icon = Icons.Filled.ArrowCircleDown,
        accent = SiloAccent.Mint,
    ),
    AccountServer(
        titleRes = CommonR.string.settings_category_accountServer,
        subtitleRes = CommonR.string.settings_category_accountServerSubtitle,
        icon = Icons.Filled.Dns,
        accent = SiloAccent.Mint,
    ),
    SupportAbout(
        titleRes = CommonR.string.settings_category_supportAbout,
        subtitleRes = CommonR.string.settings_category_supportAboutSubtitle,
        icon = Icons.Filled.Info,
        accent = SiloAccent.Amber,
    ),
}

/** Sub-destination inside the Tablet right detail pane. */
private enum class TabletDetailSubpage {
    Root,
    PlaybackAdvanced,
    ExternalSignIn,
    Acknowledgements,
}

/**
 * Unified Theatre Glass Settings screen:
 * - On **Tablet / expanded width (`maxWidth >= 600.dp`)**: renders a true 2-pane
 *   split layout with persistent left category rail (profile card, 7 categories,
 *   Sign Out) beside the active detail pane on the right.
 * - On **Phone (`maxWidth < 600.dp`)**: renders the clean single-pane Theatre
 *   Glass overview with profile card, search, the 7 unified categories, and
 *   Sign Out — pushing dedicated category pages on tap.
 */
@Composable
fun SettingsScreen(
    onLoggedOut: () -> Unit,
    onBackClick: (() -> Unit)? = null,
    onOpenGeneral: () -> Unit = {},
    onOpenInterface: () -> Unit = {},
    onOpenPlayback: () -> Unit = {},
    onOpenSubtitles: () -> Unit = {},
    onOpenDownloads: () -> Unit = {},
    onOpenAccountServer: () -> Unit = {},
    onOpenSupportAbout: () -> Unit = {},
    onNavigateToServers: () -> Unit = {},
    onPairDevice: () -> Unit = {},
    onSwitchProfile: () -> Unit = {},
    onReportSelected: (String) -> Unit = {},
    viewModel: SettingsViewModel = koinViewModel(),
    diagnosticsViewModel: DiagnosticsViewModel = koinViewModel(),
    signInViewModel: SignInSettingsViewModel = koinViewModel(),
    downloadsViewModel: DownloadsViewModel = koinViewModel(),
) {
    val state by viewModel.uiState.collectAsState()
    val downloadsState by downloadsViewModel.uiState.collectAsState()
    var confirmSignOut by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(state.loggedOut) {
        if (state.loggedOut) {
            viewModel.onLogoutConsumed()
            onLoggedOut()
        }
    }

    val showDownloadsCategory = state.downloadsCapabilityAllowed ||
        !downloadsState.isEmpty ||
        downloadsState.totalBytesUsed > 0L

    val visibleCategories = remember(showDownloadsCategory) {
        MobileSettingsCategory.entries.filter { it != MobileSettingsCategory.Downloads || showDownloadsCategory }
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .theatreGlassCanvas(),
    ) {
        val isTabletTwoPane = maxWidth >= 600.dp && LocalDensity.current.fontScale < 1.5f

        if (isTabletTwoPane) {
            TabletTwoPaneSettings(
                state = state,
                visibleCategories = visibleCategories,
                onBackClick = onBackClick,
                onSwitchProfile = onSwitchProfile,
                onNavigateToServers = onNavigateToServers,
                onPairDevice = onPairDevice,
                onReportSelected = onReportSelected,
                onSignOutClick = { confirmSignOut = true },
                viewModel = viewModel,
                diagnosticsViewModel = diagnosticsViewModel,
                signInViewModel = signInViewModel,
                downloadsViewModel = downloadsViewModel,
            )
        } else {
            PhoneSettingsOverview(
                state = state,
                visibleCategories = visibleCategories,
                connectionPathShown = connectionPathShown(viewModel),
                onBackClick = onBackClick,
                onSwitchProfile = onSwitchProfile,
                onCategorySelected = { category ->
                    when (category) {
                        MobileSettingsCategory.General -> onOpenGeneral()
                        MobileSettingsCategory.Appearance -> onOpenInterface()
                        MobileSettingsCategory.Playback -> onOpenPlayback()
                        MobileSettingsCategory.Subtitles -> onOpenSubtitles()
                        MobileSettingsCategory.Downloads -> onOpenDownloads()
                        MobileSettingsCategory.AccountServer -> onOpenAccountServer()
                        MobileSettingsCategory.SupportAbout -> onOpenSupportAbout()
                    }
                },
                onSignOutClick = { confirmSignOut = true },
            )
        }
    }

    SignOutConfirmDialog(
        visible = confirmSignOut,
        onConfirm = {
            confirmSignOut = false
            viewModel.logout()
        },
        onDismiss = { confirmSignOut = false },
    )
}

@Composable
private fun PhoneSettingsOverview(
    state: SettingsUiState,
    visibleCategories: List<MobileSettingsCategory>,
    connectionPathShown: Boolean,
    onBackClick: (() -> Unit)?,
    onSwitchProfile: () -> Unit,
    onCategorySelected: (MobileSettingsCategory) -> Unit,
    onSignOutClick: () -> Unit,
) {
    var query by rememberSaveable { mutableStateOf("") }
    val listState = rememberLazyListState()
    val titleScrolledAway by remember { derivedStateOf { listState.firstVisibleItemIndex > 0 } }
    val search = SettingsSearch(query)

    val filteredCategories = visibleCategories.filter { category ->
        matchesCategory(category, search, connectionPathShown)
    }
    val matchesSignOut = search.matches(
        *searchTerms(CommonR.string.settings_search_terms_signOut, "sign out", "account"),
    )

    Scaffold(
        topBar = {
            SiloTopBar(
                title = if (titleScrolledAway) stringResource(CommonR.string.settings_title) else "",
                onBackClick = onBackClick,
                containerColor = Color.Transparent,
                centerTitle = true,
            )
        },
        containerColor = Color.Transparent,
    ) { padding ->
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(
                start = SettingsDimens.pageGutter,
                end = SettingsDimens.pageGutter,
                bottom = SettingsDimens.pageBottomSpacer,
            ),
            verticalArrangement = Arrangement.spacedBy(SettingsDimens.sectionGap),
        ) {
            item(key = "title") {
                Column {
                    Text(
                        text = stringResource(CommonR.string.settings_title),
                        style = if (LocalDensity.current.fontScale > 1.3f) {
                            SettingsTextStyles.sectionHeader.copy(fontSize = 22.sp, lineHeight = 28.sp)
                        } else SettingsTextStyles.largeTitle,
                        color = SiloOnSurface,
                    )
                    Spacer(modifier = Modifier.height(16.dp))
                    SettingsAccountCard(
                        profile = state.activeProfile,
                        user = state.user,
                        serverHost = serverHostForSettings(state.serverUrl),
                        onClick = onSwitchProfile,
                    )
                }
            }

            item(key = "search") {
                SettingsSearchField(query = query, onQueryChange = { query = it })
            }

            if (filteredCategories.isEmpty() && !matchesSignOut) {
                item(key = "no-results") {
                    Text(
                        text = stringResourceWithNames(CommonR.string.settings_search_noResults, query.trim()),
                        style = SettingsTextStyles.rowLabel,
                        color = SiloSecondaryText,
                        textAlign = TextAlign.Center,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 36.dp),
                    )
                }
            }

            if (filteredCategories.isNotEmpty()) {
                item(key = "categories") {
                    SettingsSectionCard {
                        filteredCategories.forEachIndexed { index, category ->
                            SettingsNavigationRow(
                                label = stringResource(category.titleRes),
                                description = stringResource(category.subtitleRes),
                                icon = category.icon,
                                iconTint = category.accent,
                                showDivider = index > 0,
                                onClick = { onCategorySelected(category) },
                            )
                        }
                    }
                }
            }

            if (matchesSignOut) {
                item(key = "sign-out") {
                    SettingsSectionCard {
                        SettingsButtonRow(
                            label = stringResource(CommonR.string.settings_signOut),
                            onClick = onSignOutClick,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TabletTwoPaneSettings(
    state: SettingsUiState,
    visibleCategories: List<MobileSettingsCategory>,
    onBackClick: (() -> Unit)?,
    onSwitchProfile: () -> Unit,
    onNavigateToServers: () -> Unit,
    onPairDevice: () -> Unit,
    onReportSelected: (String) -> Unit,
    onSignOutClick: () -> Unit,
    viewModel: SettingsViewModel,
    diagnosticsViewModel: DiagnosticsViewModel,
    signInViewModel: SignInSettingsViewModel,
    downloadsViewModel: DownloadsViewModel,
) {
    var selectedCategory by rememberSaveable { mutableStateOf(MobileSettingsCategory.General) }
    var detailSubpage by rememberSaveable { mutableStateOf(TabletDetailSubpage.Root) }
    var query by rememberSaveable { mutableStateOf("") }
    val search = SettingsSearch(query)

    BackHandler(enabled = detailSubpage != TabletDetailSubpage.Root) {
        detailSubpage = TabletDetailSubpage.Root
    }

    // Keep selection valid if Downloads disappears after capability refresh
    val activeCategory = if (selectedCategory in visibleCategories) {
        selectedCategory
    } else {
        visibleCategories.first()
    }
    val connectionPathShown = connectionPathShown(viewModel)
    val filteredCategories = visibleCategories.filter { matchesCategory(it, search, connectionPathShown) }

    Row(modifier = Modifier.fillMaxSize()) {
        // Persistent left category rail
        Column(
            modifier = Modifier
                .width(300.dp)
                .fillMaxHeight()
                .background(Color.White.copy(alpha = 0.02f))
                .padding(horizontal = 14.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (onBackClick != null) {
                    IconButton(onClick = onBackClick) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(CommonR.string.common_back),
                            tint = TheatreGlassColors.PrimaryText,
                        )
                    }
                }
                Text(
                    text = stringResource(CommonR.string.settings_title),
                    style = SettingsTextStyles.largeTitle,
                    fontSize = 26.sp,
                    color = TheatreGlassColors.PrimaryText,
                )
            }

            SettingsAccountCard(
                profile = state.activeProfile,
                user = state.user,
                serverHost = serverHostForSettings(state.serverUrl),
                onClick = onSwitchProfile,
            )

            SettingsSearchField(query = query, onQueryChange = { query = it })

            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                items(filteredCategories.size, key = { filteredCategories[it].name }) { idx ->
                    val category = filteredCategories[idx]
                    val selected = category == activeCategory
                    val shape = RoundedCornerShape(12.dp)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(shape)
                            .background(if (selected) TheatreGlassColors.RailSelected else Color.Transparent)
                            .then(
                                if (selected) {
                                    Modifier.border(
                                        BorderStroke(1.dp, TheatreGlassColors.TopSpecular),
                                        shape,
                                    )
                                } else {
                                    Modifier
                                },
                            )
                            .selectable(selected = selected, role = Role.Tab) {
                                selectedCategory = category
                                detailSubpage = TabletDetailSubpage.Root
                            }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        SettingsIconTile(icon = category.icon, tint = category.accent)
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(category.titleRes),
                                style = SettingsTextStyles.rowLabel,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                color = TheatreGlassColors.PrimaryText,
                            )
                            Text(
                                text = stringResource(category.subtitleRes),
                                style = SettingsTextStyles.rowDescription,
                                color = TheatreGlassColors.SecondaryText,
                            )
                        }
                    }
                }
            }

            SettingsSectionCard {
                SettingsButtonRow(
                    label = stringResource(CommonR.string.settings_signOut),
                    onClick = onSignOutClick,
                )
            }
        }

        // Subtle vertical divider between rail and active detail pane
        Box(
            modifier = Modifier
                .width(1.dp)
                .fillMaxHeight()
                .background(TheatreGlassColors.Divider),
        )

        // Right detail pane
        Column(modifier = Modifier.weight(1f).fillMaxHeight()) {
            val detailTitle = when (detailSubpage) {
                TabletDetailSubpage.Root -> stringResource(activeCategory.titleRes)
                TabletDetailSubpage.PlaybackAdvanced -> stringResource(CommonR.string.settings_playback_advanced)
                TabletDetailSubpage.ExternalSignIn -> stringResource(CommonR.string.settings_signIn_title)
                TabletDetailSubpage.Acknowledgements -> stringResource(CommonR.string.settings_about_acknowledgements)
            }
            SiloTopBar(
                title = detailTitle,
                onBackClick = if (detailSubpage != TabletDetailSubpage.Root) {
                    { detailSubpage = TabletDetailSubpage.Root }
                } else {
                    null
                },
                containerColor = Color.Transparent,
                centerTitle = false,
            )

            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                when (detailSubpage) {
                    TabletDetailSubpage.PlaybackAdvanced -> SettingsPlaybackAdvancedPane(viewModel = viewModel)
                    TabletDetailSubpage.ExternalSignIn -> SettingsExternalSignInPane(signInViewModel = signInViewModel)
                    TabletDetailSubpage.Acknowledgements -> SettingsAcknowledgementsPane()
                    TabletDetailSubpage.Root -> when (activeCategory) {
                        MobileSettingsCategory.General -> SettingsGeneralPane(viewModel = viewModel)
                        MobileSettingsCategory.Appearance -> SettingsAppearancePane(viewModel = viewModel)
                        MobileSettingsCategory.Playback -> SettingsPlaybackPane(
                            viewModel = viewModel,
                            onOpenAdvanced = { detailSubpage = TabletDetailSubpage.PlaybackAdvanced },
                        )
                        MobileSettingsCategory.Subtitles -> SettingsSubtitlesPane(viewModel = viewModel)
                        MobileSettingsCategory.Downloads -> SettingsDownloadsPane(
                            viewModel = viewModel,
                            downloadsViewModel = downloadsViewModel,
                        )
                        MobileSettingsCategory.AccountServer -> SettingsAccountServerPane(
                            viewModel = viewModel,
                            signInViewModel = signInViewModel,
                            onSwitchProfile = onSwitchProfile,
                            onNavigateToServers = onNavigateToServers,
                            onPairDevice = onPairDevice,
                            onOpenExternalSignIn = { detailSubpage = TabletDetailSubpage.ExternalSignIn },
                        )
                        MobileSettingsCategory.SupportAbout -> SettingsSupportAboutPane(
                            diagnosticsViewModel = diagnosticsViewModel,
                            onReportSelected = onReportSelected,
                            onOpenAcknowledgements = { detailSubpage = TabletDetailSubpage.Acknowledgements },
                        )
                    }
                }
            }
        }
    }
}

/** Whether Playback shows the Silo Direct Connection path row for the active account. */
@Composable
private fun connectionPathShown(viewModel: SettingsViewModel): Boolean =
    viewModel.connectionPath?.state?.collectAsState()?.value?.visible == true

@Composable
private fun matchesCategory(
    category: MobileSettingsCategory,
    search: SettingsSearch,
    connectionPathShown: Boolean,
): Boolean =
    search.matches(stringResource(category.titleRes), stringResource(category.subtitleRes)) || when (category) {
        MobileSettingsCategory.General -> search.matches(
            *searchTerms(CommonR.string.settings_search_terms_experimental),
            *searchTerms(CommonR.string.settings_search_terms_notifications),
            *searchTerms(
                CommonR.string.settings_search_terms_profileSelection,
                "general", "startup", "profile selection", "language", "app language",
                "metadata", "audiobooks", "watch party", "features", "notifications",
            ),
        )
        MobileSettingsCategory.Appearance -> search.matches(
            *searchTerms(
                CommonR.string.settings_search_terms_interface,
                "appearance", "interface", "home", "cards", "posters", "title art",
                "theme music", "advisory age", "spoilers", "unwatched", "blur", "descriptions",
            ),
        )
        MobileSettingsCategory.Playback -> search.matches(
            *searchTerms(
                CommonR.string.settings_search_terms_playback,
                "playback", "quality", "resolution", "bitrate", "cellular", "buffering",
                "connection speed", "audio", "next episode", "skip", "intros", "recaps",
                "credits", "still watching", "picture-in-picture", "hdr", "dolby vision",
                "passthrough", "advanced", "reset",
            ),
        ) || search.matches(
            *connectionPathSearchTerms(
                shown = connectionPathShown,
                label = stringResource(CommonR.string.settingsManifest_playback_connection_path_label),
                directOnlyLabel = stringResource(CommonR.string.settingsManifest_playback_connection_path_option_direct_only),
            ),
        )
        MobileSettingsCategory.Subtitles -> search.matches(
            *searchTerms(
                CommonR.string.settings_search_terms_subtitles,
                "subtitles", "captions", "language", "mode", "forced", "font", "color",
                "background", "outline", "position", "brightness", "hdr", "dolby vision",
            ),
        )
        MobileSettingsCategory.Downloads -> search.matches(
            *searchTerms(
                CommonR.string.settings_search_terms_downloads,
                "downloads", "offline", "quality", "wi-fi", "watched", "cleanup", "storage",
            ),
        )
        MobileSettingsCategory.AccountServer -> search.matches(
            *searchTerms(CommonR.string.settings_search_terms_signIn),
            *searchTerms(CommonR.string.settings_search_terms_pairDevice),
            *searchTerms(
                CommonR.string.settings_search_terms_server,
                "account", "server", "servers", "pair", "tv", "device", "sign in", "external",
            ),
        )
        MobileSettingsCategory.SupportAbout -> search.matches(
            *searchTerms(CommonR.string.settings_search_terms_about),
            *searchTerms(
                CommonR.string.settings_search_terms_diagnostics,
                "support", "about", "diagnostics", "crash", "debug", "version", "privacy",
                "acknowledgements", "licenses", "source code",
            ),
        )
    }

internal class SettingsSearch(query: String) {
    private val needle = query.trim()
    fun matches(vararg terms: String): Boolean =
        needle.isEmpty() || terms.any { it.contains(needle, ignoreCase = true) }
}

/**
 * What finds Playback for the Silo Direct Connection path row: its English
 * names, and its label and "Direct only" option in the app's language. Nothing
 * while Playback does not show the row: a search must not lead to a page that
 * then has nothing to show for it.
 */
internal fun connectionPathSearchTerms(shown: Boolean, label: String, directOnlyLabel: String): Array<String> =
    if (shown) arrayOf("connection path", "direct", "direct only", label, directOnlyLabel) else emptyArray()

@Composable
private fun searchTerms(@StringRes id: Int, vararg english: String): Array<String> =
    (english.asList() + stringResource(id).split(',').map { it.trim() }.filter { it.isNotEmpty() })
        .distinct()
        .toTypedArray()
