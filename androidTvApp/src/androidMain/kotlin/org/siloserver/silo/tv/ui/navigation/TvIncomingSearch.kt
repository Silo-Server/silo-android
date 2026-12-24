package org.siloserver.silo.tv.ui.navigation

import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavHostController
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.update
import org.koin.compose.koinInject
import org.koin.core.qualifier.named
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.profiles.ProfileLaunchPreferences
import org.siloserver.silo.common.remote.RemoteDevices
import org.siloserver.silo.common.search.SearchLink
import org.siloserver.silo.model.server.ServerEntry
import org.siloserver.silo.network.IdentityTransitionBarrier
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.repository.WatchTogetherRepository
import org.siloserver.silo.tv.cast.TvSiloCastReceiver
import org.siloserver.silo.tv.ui.screens.watchparty.TvWatchPartyConfirmDialog
import org.siloserver.silo.watchtogether.RoomSession
import java.io.Serializable

/**
 * The profile open on this TV itself, never one a phone lends it for a title.
 * The parts nobody has signed in to or chosen yet are null.
 */
internal data class TvViewer(
    val serverId: String?,
    val accountId: String?,
    val profileId: String?,
) : Serializable {
    /**
     * Whether what this viewer asked for may still open for [now]. A part that
     * was not chosen yet allows any, so a search that arrives at sign-in or
     * Who's Watching goes to the first profile opened there.
     */
    fun mayBe(now: TvViewer): Boolean =
        (serverId == null || serverId == now.serverId) &&
            (accountId == null || accountId == now.accountId) &&
            (profileId == null || profileId == now.profileId)
}

/** A search from outside Silo, with who and what was on screen when it arrived. */
internal data class TvSearchArrival(
    val link: String,
    val viewer: TvViewer,
    /** The back stack entry of the player that was on top, if one was. */
    val playerEntryId: String?,
) : Serializable

internal enum class TvSearchStep {
    /** Nothing yet: a profile has still to be chosen, or a phone is in charge of the screen. */
    Wait,
    Drop,
    AskToLeaveParty,
    ClosePlayer,

    /** Close whatever covers the shell. */
    ShowShell,
    Open,
}

/** What to do next with the search in [arrival], now that [viewer] is watching and [route] is on top. */
internal fun tvSearchStep(
    arrival: TvSearchArrival,
    viewer: TvViewer,
    choosingProfile: Boolean,
    route: String?,
    entryId: String?,
    partyPlayerOpen: Boolean,
    phoneInCharge: Boolean,
): TvSearchStep = when {
    !arrival.viewer.mayBe(viewer) -> TvSearchStep.Drop
    choosingProfile -> TvSearchStep.Wait
    // Playback that started after the search is what the viewer wants now.
    route == TvRoute.Player.ROUTE && entryId != arrival.playerEntryId -> TvSearchStep.Drop
    partyPlayerOpen -> TvSearchStep.AskToLeaveParty
    route == TvRoute.Player.ROUTE -> TvSearchStep.ClosePlayer
    phoneInCharge -> TvSearchStep.Wait
    route == TvRoute.Main.route -> TvSearchStep.Open
    else -> TvSearchStep.ShowShell
}

/**
 * The link a created Silo starts with. Android hands a recreated Silo the
 * intent that opened it once more. A search in there was taken long ago,
 * perhaps by somebody else, unless it was still waiting ([waitingSearch]) when
 * Silo's state was saved.
 */
internal fun tvLinkAtCreation(intentLink: Uri?, recreated: Boolean, waitingSearch: String?): Uri? = when {
    waitingSearch != null -> Uri.parse(waitingSearch)
    recreated && intentLink != null && SearchLink.term(intentLink) != null -> null
    else -> intentLink
}

/**
 * Takes a search from outside Silo (see [SearchLink]) from the pending link to
 * the Search screen. The link stays pending until Search has the term, so it
 * can wait for a profile, a phone or the viewer's answer about a Watch Party.
 */
internal class TvIncomingSearch(
    private val navController: NavHostController,
    private val pendingLink: MutableStateFlow<Uri?>,
    private val serverRegistry: ServerRegistry,
    private val profileLaunchPreferences: ProfileLaunchPreferences,
    private val tokenManager: TokenManager,
    private val siloCastReceiver: TvSiloCastReceiver,
    private val identityTransitions: IdentityTransitionBarrier,
    private val watchParty: WatchTogetherRepository,
    private val roomSession: RoomSession,
    private val remoteDevices: RemoteDevices,
    arrival: MutableState<TvSearchArrival?>,
) {
    private var arrival by arrival
    private var step by mutableStateOf<TvSearchStep?>(null)

    /** The term for the shell to open Search with; null when there is none. */
    val term: String?
        get() = arrival?.takeIf { step == TvSearchStep.Open }?.let { SearchLink.term(Uri.parse(it.link)) }

    val asksToLeaveParty: Boolean get() = step == TvSearchStep.AskToLeaveParty

    /** Whether the player in this back stack entry should close, as on Back. */
    fun closesPlayer(entryId: String): Boolean =
        step == TvSearchStep.ClosePlayer && arrival?.playerEntryId == entryId

    /** Search has the term, or the viewer chose to stay in the party. */
    fun finish() {
        step = null
        val finished = arrival?.link
        // A newer search may have arrived meanwhile; that one stays.
        pendingLink.update { link -> link?.takeIf { it.toString() != finished } }
    }

    fun leaveParty() {
        if (arrival?.playerEntryId != null) {
            // The party's player is on screen, and leaves the party as it closes.
            step = TvSearchStep.ClosePlayer
        } else {
            step = TvSearchStep.Wait
            roomSession.depart(closeRoom = false)
        }
    }

    suspend fun run() {
        // Everything that can end a wait, besides the screen changing.
        val changes = merge(
            serverRegistry.activeEntry,
            profileLaunchPreferences.state,
            siloCastReceiver.standbyState,
            identityTransitions.transitions,
            watchParty.roomSnapshot.map { it != null }.distinctUntilChanged(),
        )
        combine(pendingLink, navController.currentBackStackEntryFlow, changes) { link, entry, _ -> link to entry }
            .collect { (link, entry) ->
                if (link != null && SearchLink.term(link) != null) {
                    advance(link, entry)
                } else {
                    arrival = null
                    step = null
                }
            }
    }

    private suspend fun advance(link: Uri, entry: NavBackStackEntry) {
        val viewer = serverRegistry.activeEntry.value.viewer()
        val route = entry.destination.route
        // The last viewer's profile is about to give way to Who's Watching.
        val profileExpired = profileLaunchPreferences.requiresSelectionAfterBackground()
        val current = arrival?.takeIf { it.link == link.toString() } ?: TvSearchArrival(
            link = link.toString(),
            viewer = if (profileExpired) viewer.copy(profileId = null) else viewer,
            playerEntryId = entry.id.takeIf { route == TvRoute.Player.ROUTE },
        )
        val choosingProfile = profileExpired || route == null || route in preMainAuthRoutes ||
            // Change Account stands in for Who's Watching while no profile is open.
            (route == TvRoute.ChangeAccount.ROUTE && viewer.profileId.isNullOrBlank())
        val next = tvSearchStep(
            arrival = current,
            viewer = viewer,
            choosingProfile = choosingProfile,
            route = route,
            entryId = entry.id,
            partyPlayerOpen = partyPlayerOpen(),
            phoneInCharge = siloCastReceiver.standbyState.value != null || tokenManager.hasTemporaryScope(),
        )
        // From the first profile opened on, the search is that viewer's.
        arrival = if (choosingProfile) current else current.copy(viewer = viewer)
        step = next
        when (next) {
            TvSearchStep.Drop -> finish()
            TvSearchStep.ShowShell -> navController.popBackStack(TvRoute.Main.route, inclusive = false)
            // The rooms picker lies above every screen and would hide the results.
            TvSearchStep.Open -> remoteDevices.closePicker()
            else -> Unit
        }
    }

    private fun partyPlayerOpen(): Boolean =
        watchParty.roomSnapshot.value != null &&
            runCatching { navController.getBackStackEntry(TvRoute.Player.ROUTE) }.getOrNull()
                ?.arguments?.getString(TvRoute.Player.ARG_ROOM_ID) != null

    private fun ServerEntry?.viewer() = TvViewer(serverId = this?.id, accountId = this?.accountId, profileId = this?.profileId)
}

@Composable
internal fun rememberTvIncomingSearch(navController: NavHostController): TvIncomingSearch {
    val pendingLink: MutableStateFlow<Uri?> = koinInject(qualifier = named("pendingDeepLink"))
    val serverRegistry: ServerRegistry = koinInject()
    val profileLaunchPreferences: ProfileLaunchPreferences = koinInject()
    val tokenManager: TokenManager = koinInject()
    val siloCastReceiver: TvSiloCastReceiver = koinInject()
    val identityTransitions: IdentityTransitionBarrier = koinInject()
    val watchParty: WatchTogetherRepository = koinInject()
    val roomSession: RoomSession = koinInject()
    val remoteDevices: RemoteDevices = koinInject()
    val arrival = rememberSaveable { mutableStateOf<TvSearchArrival?>(null) }
    val search = remember(navController) {
        TvIncomingSearch(
            navController = navController,
            pendingLink = pendingLink,
            serverRegistry = serverRegistry,
            profileLaunchPreferences = profileLaunchPreferences,
            tokenManager = tokenManager,
            siloCastReceiver = siloCastReceiver,
            identityTransitions = identityTransitions,
            watchParty = watchParty,
            roomSession = roomSession,
            remoteDevices = remoteDevices,
            arrival = arrival,
        )
    }
    LaunchedEffect(search) { search.run() }
    return search
}

/**
 * Search would take the place of the party's film, so ask first, as Play on
 * another title does during a party.
 */
@Composable
internal fun TvLeavePartyToSearchDialog(search: TvIncomingSearch) {
    if (!search.asksToLeaveParty) return
    TvWatchPartyConfirmDialog(
        title = stringResource(CommonR.string.player_watchParty_leaveTitle),
        message = stringResource(CommonR.string.watchParty_soloGuard_tvBody),
        confirmLabel = stringResource(CommonR.string.watchParty_options_leave),
        onConfirm = search::leaveParty,
        onDismiss = search::finish,
    )
}
