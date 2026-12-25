package org.siloserver.silo.android.ui.screens.settings

import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.border
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.selection.selectable
import org.siloserver.silo.android.ui.theme.SiloAccent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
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
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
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
import androidx.compose.ui.unit.Dp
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
    NotInterested,
}

/**
 * Unified Theatre Glass Settings screen:
 * - On **Tablet / expanded width** ([settingsRailWidth]): renders a true 2-pane
 *   split layout with persistent left category rail (profile card, 7 categories,
 *   Sign Out) beside the active detail pane on the right.
 * - On **Phone**: renders the clean single-pane Theatre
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
    onOpenTitle: (contentId: String) -> Unit = {},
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

    // Rotating a small tablet leaves two panes and comes back: keep the open page.
    val twoPaneState = rememberSaveableStateHolder()

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .theatreGlassCanvas(),
    ) {
        val railWidth = settingsRailWidth(maxWidth, LocalDensity.current.fontScale)

        if (railWidth != null) {
            twoPaneState.SaveableStateProvider("two-pane") {
                TabletTwoPaneSettings(
                    railWidth = railWidth,
                    showDescriptions = maxWidth >= WideRailWindowWidth,
                    state = state,
                    visibleCategories = visibleCategories,
                    onBackClick = onBackClick,
                    onSwitchProfile = onSwitchProfile,
                    onNavigateToServers = onNavigateToServers,
                    onPairDevice = onPairDevice,
                    onReportSelected = onReportSelected,
                    onOpenTitle = onOpenTitle,
                    onSignOutClick = { confirmSignOut = true },
                    viewModel = viewModel,
                    diagnosticsViewModel = diagnosticsViewModel,
                    signInViewModel = signInViewModel,
                    downloadsViewModel = downloadsViewModel,
                )
            }
        } else {
            PhoneSettingsOverview(
                state = state,
                visibleCategories = visibleCategories,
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
        matchesCategory(category, search)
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
        SettingsPageColumn(
            topPadding = 0.dp,
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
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

/** From this width the rail has room for each category's description. */
private val WideRailWindowWidth = 720.dp

/**
 * The category rail's width in two-pane Settings, or null where the page needs
 * the whole window: below 620dp, or with large text. The same breakpoints as
 * iPad and an unfolded iPhone. The wide rail is 20dp wider than theirs, or
 * nearly every description would wrap.
 */
private fun settingsRailWidth(windowWidth: Dp, fontScale: Float): Dp? = when {
    windowWidth < 620.dp || fontScale >= 1.5f -> null
    windowWidth < WideRailWindowWidth -> (windowWidth * 0.32f).coerceAtLeast(212.dp)
    else -> 300.dp
}

@Composable
private fun TabletTwoPaneSettings(
    railWidth: Dp,
    showDescriptions: Boolean,
    state: SettingsUiState,
    visibleCategories: List<MobileSettingsCategory>,
    onBackClick: (() -> Unit)?,
    onSwitchProfile: () -> Unit,
    onNavigateToServers: () -> Unit,
    onPairDevice: () -> Unit,
    onReportSelected: (String) -> Unit,
    onOpenTitle: (contentId: String) -> Unit,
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
    val filteredCategories = visibleCategories.filter { matchesCategory(it, search) }

    Row(modifier = Modifier.fillMaxSize()) {
        // Persistent left category rail
        Column(
            modifier = Modifier
                .fillMaxHeight()
                .background(Color.White.copy(alpha = 0.02f))
                .windowInsetsPadding(
                    WindowInsets.safeDrawing.only(WindowInsetsSides.Start + WindowInsetsSides.Vertical),
                )
                .width(railWidth)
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

            // One scrolling list, so a short window doesn't squeeze the categories
            // between the card and Sign Out. Sign Out stays at the bottom when
            // there is room.
            BoxWithConstraints(modifier = Modifier.weight(1f)) {
                Column(
                    modifier = Modifier
                        .verticalScroll(rememberScrollState())
                        .heightIn(min = maxHeight),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    SettingsAccountCard(
                        profile = state.activeProfile,
                        user = state.user,
                        serverHost = serverHostForSettings(state.serverUrl),
                        onClick = onSwitchProfile,
                    )

                    SettingsSearchField(query = query, onQueryChange = { query = it })

                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        filteredCategories.forEach { category ->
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
                                    if (showDescriptions) {
                                        Text(
                                            text = stringResource(category.subtitleRes),
                                            style = SettingsTextStyles.rowDescription,
                                            color = TheatreGlassColors.SecondaryText,
                                        )
                                    }
                                }
                            }
                        }
                    }

                    Spacer(modifier = Modifier.weight(1f))

                    SettingsSectionCard {
                        SettingsButtonRow(
                            label = stringResource(CommonR.string.settings_signOut),
                            onClick = onSignOutClick,
                        )
                    }
                }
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
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .consumeWindowInsets(WindowInsets.safeDrawing.only(WindowInsetsSides.Start))
                .windowInsetsPadding(
                    WindowInsets.safeDrawing.only(WindowInsetsSides.End + WindowInsetsSides.Bottom),
                ),
        ) {
            val detailTitle = when (detailSubpage) {
                TabletDetailSubpage.Root -> stringResource(activeCategory.titleRes)
                TabletDetailSubpage.PlaybackAdvanced -> stringResource(CommonR.string.settings_playback_advanced)
                TabletDetailSubpage.ExternalSignIn -> stringResource(CommonR.string.settings_signIn_title)
                TabletDetailSubpage.Acknowledgements -> stringResource(CommonR.string.settings_about_acknowledgements)
                TabletDetailSubpage.NotInterested -> stringResource(CommonR.string.settings_notInterested_title)
            }
            // As wide as the page's column, so the title lines up with the rows.
            Box(Modifier.align(Alignment.CenterHorizontally).widthIn(max = SettingsDimens.pageMaxWidth)) {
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
            }

            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                when (detailSubpage) {
                    TabletDetailSubpage.PlaybackAdvanced -> SettingsPlaybackAdvancedPane(viewModel = viewModel)
                    TabletDetailSubpage.ExternalSignIn -> SettingsExternalSignInPane(signInViewModel = signInViewModel)
                    TabletDetailSubpage.Acknowledgements -> SettingsAcknowledgementsPane()
                    TabletDetailSubpage.NotInterested -> SettingsNotInterestedPane(onItemClick = onOpenTitle)
                    TabletDetailSubpage.Root -> when (activeCategory) {
                        MobileSettingsCategory.General -> SettingsGeneralPane(
                            viewModel = viewModel,
                            onOpenNotInterested = { detailSubpage = TabletDetailSubpage.NotInterested },
                        )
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

@Composable
private fun matchesCategory(
    category: MobileSettingsCategory,
    search: SettingsSearch,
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
            "not interested", "recommendations", stringResource(CommonR.string.settings_notInterested_title),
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

@Composable
private fun searchTerms(@StringRes id: Int, vararg english: String): Array<String> =
    (english.asList() + stringResource(id).split(',').map { it.trim() }.filter { it.isNotEmpty() })
        .distinct()
        .toTypedArray()
