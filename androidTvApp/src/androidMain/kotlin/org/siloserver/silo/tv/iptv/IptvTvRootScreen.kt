package org.siloserver.silo.tv.iptv

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinViewModel
import org.siloserver.silo.iptv.player.IptvPlayerController
import org.siloserver.silo.iptv.sync.IptvSyncWorker
import org.siloserver.silo.iptv.viewmodel.IptvGuideViewModel

private enum class IptvTvSurface { GUIDE, SEARCH, SETTINGS, PLAYER }

/**
 * Root composable mounted by the `Live TV` tab inside `TvMainShell`.
 *
 * Manages transitions between Guide, Search, Live TV Settings, and the
 * full-screen Live Player cleanly without modifying Silo's VOD player or routes.
 */
@Composable
fun IptvTvRootScreen(
    contentTopInset: Dp,
    onRequestTopMenuFocus: () -> Unit,
    onFullScreenPlayerChanged: (Boolean) -> Unit = {},
) {
    val context = LocalContext.current
    val viewModel: IptvGuideViewModel = koinViewModel()
    val playerController: IptvPlayerController = koinInject()
    val state by viewModel.uiState.collectAsState()
    var surface by remember { mutableStateOf(IptvTvSurface.GUIDE) }

    LaunchedEffect(Unit) {
        IptvSyncWorker.schedule(context)
    }

    LaunchedEffect(surface) {
        onFullScreenPlayerChanged(surface == IptvTvSurface.PLAYER)
    }

    Box(modifier = Modifier.fillMaxSize()) {
        when (surface) {
            IptvTvSurface.GUIDE -> {
                if (!state.hasAccounts) {
                    IptvTvEmptyOnboardingScreen(
                        contentTopInset = contentTopInset,
                        viewModel = viewModel,
                        onRequestTopMenuFocus = onRequestTopMenuFocus,
                    )
                } else {
                    IptvTvGuideScreen(
                        state = state,
                        contentTopInset = contentTopInset,
                        onSelectCategory = viewModel::selectCategory,
                        onUnlockCategory = viewModel::unlockCategoryWithPin,
                        onSetMode = viewModel::setMode,
                        onHeroFocus = { ch, prog -> viewModel.onHeroFocused(ch, prog) },
                        onWatchLive = { ch, prog ->
                            val progs = state.programsByChannelKey["${ch.accountId}|${ch.channelKey}"].orEmpty()
                            val live = prog?.takeIf { it.isLiveAt(state.nowMs) }
                                ?: progs.firstOrNull { it.isLiveAt(state.nowMs) }
                            val next = progs.firstOrNull { it.startUtcMs >= (live?.endUtcMs ?: state.nowMs) }
                            playerController.openLive(ch, state.visibleChannels, live, next)
                            surface = IptvTvSurface.PLAYER
                        },
                        onStartOver = { ch, prog ->
                            playerController.openCatchUp(ch, prog, state.visibleChannels)
                            surface = IptvTvSurface.PLAYER
                        },
                        onToggleFavorite = viewModel::toggleFavorite,
                        onToggleReminder = viewModel::toggleReminder,
                        onCycleFilter = viewModel::cycleFilterChip,
                        onShiftDay = viewModel::shiftDay,
                        onJumpToNow = viewModel::jumpToNow,
                        onOpenSearch = { surface = IptvTvSurface.SEARCH },
                        onOpenSettings = { surface = IptvTvSurface.SETTINGS },
                        onRequestTopMenuFocus = onRequestTopMenuFocus,
                    )
                }
            }

            IptvTvSurface.SEARCH -> {
                IptvTvSearchScreen(
                    query = state.searchQuery,
                    result = state.searchResult,
                    contentTopInset = contentTopInset,
                    onQueryChange = viewModel::updateSearchQuery,
                    onWatchChannel = { ch ->
                        playerController.openLive(ch, state.visibleChannels.ifEmpty { listOf(ch) })
                        surface = IptvTvSurface.PLAYER
                    },
                    onOpenProgram = { ch, prog ->
                        if (prog.isPastAt(state.nowMs) && ch.hasArchive && state.settings.catchUpEnabled) {
                            playerController.openCatchUp(ch, prog, state.visibleChannels.ifEmpty { listOf(ch) })
                        } else {
                            playerController.openLive(ch, state.visibleChannels.ifEmpty { listOf(ch) }, prog)
                        }
                        surface = IptvTvSurface.PLAYER
                    },
                    onBack = { surface = IptvTvSurface.GUIDE },
                )
            }

            IptvTvSurface.SETTINGS -> {
                IptvTvSettingsScreen(
                    state = state,
                    viewModel = viewModel,
                    contentTopInset = contentTopInset,
                    onBack = { surface = IptvTvSurface.GUIDE },
                )
            }

            IptvTvSurface.PLAYER -> {
                val activeCh = playerController.state.collectAsState().value.channel
                val isFav = activeCh != null &&
                    state.channelPrefs["${activeCh.accountId}|${activeCh.channelKey}"]?.isFavorite == true
                IptvTvPlayerScreen(
                    controller = playerController,
                    isFavorite = isFav,
                    showStatsByDefault = state.settings.showStatsHudByDefault,
                    onToggleFavorite = viewModel::toggleFavorite,
                    onClose = { surface = IptvTvSurface.GUIDE },
                )
            }
        }
    }
}
