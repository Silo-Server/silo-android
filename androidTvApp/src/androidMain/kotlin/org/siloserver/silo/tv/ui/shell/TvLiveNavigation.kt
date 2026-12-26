package org.siloserver.silo.tv.ui.shell

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import org.siloserver.silo.livetv.LiveTvHomeRow
import org.siloserver.silo.livetv.OnNowEntry
import org.siloserver.silo.model.livetv.TvHomeRow
import org.siloserver.silo.model.server.AccountEntry

internal data class TvLiveMenuOwner(val serverId: String, val accountId: String, val profileId: String)

internal fun AccountEntry?.liveMenuOwner(): TvLiveMenuOwner? {
    if (this == null || needsSignIn) return null
    return TvLiveMenuOwner(serverId, localAccountId, profileId ?: return null)
}

/** Android can recreate the activity directly in the guide, while Home is absent.
 * Retain only the current profile's menu. Requests and return rows belong to
 * one navigation host and must never replay after recreation. */
internal class TvLiveMenuStore : ViewModel() {
    private var owner: TvLiveMenuOwner? = null
    private var menu = TvLiveNavigation.Menu()

    fun navigationFor(profile: TvLiveMenuOwner?): TvLiveNavigation {
        if (profile == null || profile != owner) {
            owner = profile
            menu = TvLiveNavigation.Menu()
        }
        return TvLiveNavigation(menu)
    }
}

/** The immersive player and the shell use different navigation hosts. Share
 * their menu data and a single selection, never a disposed shell's callbacks. */
class TvLiveNavigation internal constructor(menu: Menu = Menu()) {
    internal class Menu {
        val roots = mutableStateOf(visibleTvRoots(emptyList()))
        val account = mutableStateOf(TvAccountState())
    }

    var roots by menu.roots
    var account by menu.account
    var pending by mutableStateOf<Target?>(null)

    /** A resumed shell may still be waiting for its permitted tabs. Never open a
     * missing library via an old menu snapshot, even through a drop-down. */
    fun takePending(visibleRoots: List<TvRootDestination>, librariesReady: Boolean): Target? {
        val selection = pending ?: return null
        val root = when (selection) {
            is Target.Root -> selection.destination
            is Target.Panel -> (selection.panel as? TvTopMenuPanel.Root)?.dest
            Target.Search -> null
        }
        if (root is TvRootDestination.LibraryType && !librariesReady) return null
        pending = null
        return if (root != null && root !in visibleRoots) Target.Root(TvRootDestination.Home) else selection
    }

    data class HomeRequest(val row: TvHomeRow, val watchId: String? = null, val details: OnNowEntry? = null)
    var homeRequest: HomeRequest? = null

    // This navigation object belongs to one server, account and profile.
    // The guide consumes the request on entry. Home needs the rows on the
    // first frame back, before its asynchronous refresh can place them.
    private var returnRows: Pair<Long, List<LiveTvHomeRow>>? = null

    fun openFromHome(request: HomeRequest, rows: Collection<LiveTvHomeRow>, generation: Long) {
        homeRequest = request
        returnRows = generation to rows.toList()
    }

    fun takeHomeRows(generation: Long): List<LiveTvHomeRow> {
        val snapshot = returnRows
        returnRows = null
        return snapshot?.takeIf { it.first == generation }?.second.orEmpty()
    }

    sealed interface Target {
        data class Root(val destination: TvRootDestination) : Target
        data class Panel(val panel: TvTopMenuPanel) : Target
        data object Search : Target
    }
}
