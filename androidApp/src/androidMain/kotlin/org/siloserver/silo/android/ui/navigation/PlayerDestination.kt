package org.siloserver.silo.android.ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.navigation.NamedNavArgument
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavController
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavType
import androidx.navigation.compose.composable
import androidx.navigation.navArgument
import kotlinx.coroutines.flow.first
import org.koin.compose.viewmodel.koinViewModel
import org.siloserver.silo.android.ui.components.LocalGlassBackdrop
import org.siloserver.silo.android.ui.screens.player.MobilePlayerRouteTarget
import org.siloserver.silo.android.ui.screens.player.PlaySource
import org.siloserver.silo.android.ui.screens.player.PlayerScreen
import org.siloserver.silo.android.ui.screens.player.PlayerViewModel
import org.siloserver.silo.common.player.video.VideoPlayerRouteArgs
import org.siloserver.silo.network.apiv2.RemoteStart

private val PlayerArguments: List<NamedNavArgument> =
    listOf(navArgument("contentId") { type = NavType.StringType }) +
        listOf(
            "libraryId",
            "fileId",
            "quality",
            "audioTrackIndex",
            "subtitleTrackIndex",
            "resumePosition",
            "roomId",
            "shuffleId",
            "versionChosen",
            "playSource",
        ).map { name ->
            navArgument(name) {
                type = NavType.StringType
                nullable = true
                defaultValue = null
            }
        }

/**
 * The video player. Solo video opens it in [org.siloserver.silo.android.PlayerActivity],
 * so Picture in Picture leaves the app free to browse. A Watch Party opens it
 * inside the app: party video never enters Picture in Picture, and it moves on
 * to the lobby and the hub.
 *
 * @param onTargetProvider receives a way to ask what is playing once there is an answer, and null when this player is gone
 * @param ready false holds a new player back, such as until another one has let go of the shared engine
 */
internal fun NavGraphBuilder.playerDestination(
    onClose: () -> Unit,
    onOpenPartyHub: () -> Unit,
    onOpenPartyLobby: (roomId: String) -> Unit,
    onTargetProvider: ((() -> MobilePlayerRouteTarget?)?) -> Unit = {},
    ready: @Composable () -> Boolean = { true },
    remoteStart: (NavBackStackEntry) -> RemoteEntry? = { null },
) {
    composable(route = Route.Player.ROUTE, arguments = PlayerArguments) { entry ->
        val remote = remember(entry.id) { remoteStart(entry) }
        if (remote != null && remote.start == null) {
            LaunchedEffect(entry.id) { onClose() }
        } else if (ready()) {
            Player(entry, onClose, onOpenPartyHub, onOpenPartyLobby, onTargetProvider, remote?.start)
        }
    }
}

/** A player entry another device opened; [start] is null once that command is over. */
internal class RemoteEntry(val start: RemoteStart?)

/** Waits until a player that was closed is off the screen, and so has let go of the shared engine. */
internal suspend fun NavController.awaitPlayerGone() {
    visibleEntries.first { shown -> shown.none { it.destination.route == Route.Player.ROUTE } }
}

@Composable
private fun Player(
    entry: NavBackStackEntry,
    onClose: () -> Unit,
    onOpenPartyHub: () -> Unit,
    onOpenPartyLobby: (roomId: String) -> Unit,
    onTargetProvider: ((() -> MobilePlayerRouteTarget?)?) -> Unit,
    remoteStart: RemoteStart?,
) {
    val viewModel = koinViewModel<PlayerViewModel>()
    LaunchedEffect(viewModel) {
        viewModel.uiState.first { it.error != null || viewModel.currentExternalRouteTarget() != null }
        onTargetProvider(viewModel::currentExternalRouteTarget)
    }
    DisposableEffect(viewModel) {
        onDispose { onTargetProvider(null) }
    }
    val arguments = entry.arguments
    // Nothing can sample the video, so menus over it stay opaque.
    CompositionLocalProvider(LocalGlassBackdrop provides null) {
        PlayerScreen(
            remotePlayback = remoteStart,
            libraryId = arguments?.getString("libraryId")?.toIntOrNull(),
            contentId = arguments?.getString("contentId") ?: "",
            initialFileId = arguments?.getString("fileId")?.toIntOrNull(),
            initialVersionChosen = arguments?.getString("versionChosen") == "true",
            source = PlaySource.fromWire(arguments?.getString("playSource")),
            initialQuality = VideoPlayerRouteArgs.normalizeQuality(arguments?.getString("quality")),
            initialAudioTrackIndex = arguments?.getString("audioTrackIndex")?.toIntOrNull(),
            initialSubtitleTrackIndex = arguments?.getString("subtitleTrackIndex")?.toIntOrNull(),
            resumePositionOverride = VideoPlayerRouteArgs.parseResumePosition(arguments?.getString("resumePosition")),
            roomId = arguments?.getString("roomId"),
            shuffleId = arguments?.getString("shuffleId"),
            onClose = onClose,
            onOpenPartyHub = onOpenPartyHub,
            onOpenPartyLobby = onOpenPartyLobby,
            viewModel = viewModel,
        )
    }
}
