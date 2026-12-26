package org.siloserver.silo.android.iptv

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
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinViewModel
import org.siloserver.silo.android.ui.navigation.LocalBottomChromeInset
import org.siloserver.silo.iptv.player.IptvPlayerController
import org.siloserver.silo.iptv.sync.IptvSyncWorker
import org.siloserver.silo.iptv.viewmodel.IptvGuideViewModel

private enum class IptvPhoneSurface { GUIDE, SEARCH, SETTINGS, PLAYER }

@Composable
fun IptvPhoneRootScreen() {
    val context = LocalContext.current
    val viewModel: IptvGuideViewModel = koinViewModel()
    val playerController: IptvPlayerController = koinInject()
    val state by viewModel.uiState.collectAsState()
    val bottomInset = LocalBottomChromeInset.current
    var surface by remember { mutableStateOf(IptvPhoneSurface.GUIDE) }

    LaunchedEffect(Unit) {
        IptvSyncWorker.schedule(context)
    }

    Box(modifier = Modifier.fillMaxSize()) {
        when (surface) {
            IptvPhoneSurface.GUIDE -> {
                if (!state.hasAccounts) {
                    IptvPhoneOnboardingScreen(
                        viewModel = viewModel,
                        bottomPadding = bottomInset,
                    )
                } else {
                    IptvPhoneGuideScreen(
                        state = state,
                        bottomPadding = bottomInset,
                        onSelectCategory = viewModel::selectCategory,
                        onUnlockCategory = viewModel::unlockCategoryWithPin,
                        onSetFilter = viewModel::setFilterChip,
                        onShiftDay = viewModel::shiftDay,
                        onJumpToNow = viewModel::jumpToNow,
                        onWatchLive = { ch, prog ->
                            val progs = state.programsByChannelKey["${ch.accountId}|${ch.channelKey}"].orEmpty()
                            val live = prog?.takeIf { it.isLiveAt(state.nowMs) } ?: progs.firstOrNull { it.isLiveAt(state.nowMs) }
                            val next = progs.firstOrNull { it.startUtcMs >= (live?.endUtcMs ?: state.nowMs) }
                            playerController.openLive(ch, state.visibleChannels, live, next)
                            surface = IptvPhoneSurface.PLAYER
                        },
                        onStartOver = { ch, prog ->
                            playerController.openCatchUp(ch, prog, state.visibleChannels)
                            surface = IptvPhoneSurface.PLAYER
                        },
                        onToggleFavorite = viewModel::toggleFavorite,
                        onOpenSearch = { surface = IptvPhoneSurface.SEARCH },
                        onOpenSettings = { surface = IptvPhoneSurface.SETTINGS },
                    )
                }
            }

            IptvPhoneSurface.SEARCH -> {
                IptvPhoneSearchScreen(
                    query = state.searchQuery,
                    result = state.searchResult,
                    bottomPadding = bottomInset,
                    onQueryChange = viewModel::updateSearchQuery,
                    onWatchChannel = { ch ->
                        playerController.openLive(ch, state.visibleChannels.ifEmpty { listOf(ch) })
                        surface = IptvPhoneSurface.PLAYER
                    },
                    onOpenProgram = { ch, prog ->
                        if (prog.isPastAt(state.nowMs) && ch.hasArchive && state.settings.catchUpEnabled) {
                            playerController.openCatchUp(ch, prog, state.visibleChannels.ifEmpty { listOf(ch) })
                        } else {
                            playerController.openLive(ch, state.visibleChannels.ifEmpty { listOf(ch) }, prog)
                        }
                        surface = IptvPhoneSurface.PLAYER
                    },
                    onBack = { surface = IptvPhoneSurface.GUIDE },
                )
            }

            IptvPhoneSurface.SETTINGS -> {
                IptvPhoneSettingsScreen(
                    state = state,
                    viewModel = viewModel,
                    bottomPadding = bottomInset,
                    onBack = { surface = IptvPhoneSurface.GUIDE },
                )
            }

            IptvPhoneSurface.PLAYER -> {
                val activeCh = playerController.state.collectAsState().value.channel
                val isFav = activeCh != null &&
                    state.channelPrefs["${activeCh.accountId}|${activeCh.channelKey}"]?.isFavorite == true
                IptvPhonePlayerScreen(
                    controller = playerController,
                    isFavorite = isFav,
                    showStatsByDefault = state.settings.showStatsHudByDefault,
                    onToggleFavorite = viewModel::toggleFavorite,
                    onClose = { surface = IptvPhoneSurface.GUIDE },
                )
            }
        }
    }
}
