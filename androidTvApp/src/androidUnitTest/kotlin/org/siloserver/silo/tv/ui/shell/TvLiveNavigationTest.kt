package org.siloserver.silo.tv.ui.shell

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.siloserver.silo.common.ui.components.ProfileAvatarRef
import org.siloserver.silo.model.server.AccountEntry

class TvLiveNavigationTest {
    private val movies = TvRootDestination.LibraryType(TvLibraryTabType.Movies)
    private val defaults = visibleTvRoots(emptyList())
    private val account = AccountEntry(localAccountId = "viewer", serverId = "server", profileId = "one")

    @Test
    fun recreatingTheGuideKeepsItsMenuWithoutReplayingThePreviousRequest() {
        val store = TvLiveMenuStore()
        val original = store.navigationFor(account.liveMenuOwner())
        original.roots = defaults + movies
        original.account = TvAccountState(displayName = "Alex", avatar = ProfileAvatarRef("preset:farm-cow"))
        original.pending = TvLiveNavigation.Target.Root(movies)

        val restored = store.navigationFor(account.copy(lastUsedAtEpochMs = 42).liveMenuOwner())
        assertEquals(original.roots, restored.roots)
        assertEquals(original.account, restored.account)
        assertNull(restored.pending)
        // A retained tab still requires the refreshed library permissions.
        restored.pending = TvLiveNavigation.Target.Root(movies)
        assertEquals(TvLiveNavigation.Target.Root(TvRootDestination.Home), restored.takePending(defaults, librariesReady = true))
    }

    @Test
    fun switchingOrSigningOutDiscardsTheMenuEvenWhenTheSameProfileReturns() {
        for (other in listOf(
            account.copy(serverId = "other"),
            account.copy(localAccountId = "other"),
            account.copy(profileId = "two"),
            account.copy(profileId = null),
            account.copy(needsSignIn = true),
            null,
        )) {
            val store = TvLiveMenuStore()
            val original = store.navigationFor(account.liveMenuOwner())
            original.roots = defaults + movies
            original.account = TvAccountState(displayName = "Alex")
            val switched = store.navigationFor(other.liveMenuOwner())
            assertEquals(defaults, switched.roots)
            assertEquals(TvAccountState(), switched.account)
            val returned = store.navigationFor(account.liveMenuOwner())
            assertEquals(defaults, returned.roots)
            assertEquals(TvAccountState(), returned.account)
        }
    }

    @Test
    fun selectionWaitsForLibrariesAndHandsOffOnce() {
        val nav = TvLiveNavigation()
        val selection = TvLiveNavigation.Target.Root(movies)
        nav.pending = selection
        assertNull(nav.takePending(defaults, librariesReady = false))
        assertEquals(selection, nav.takePending(defaults + movies, librariesReady = true))
        assertNull(nav.takePending(defaults + movies, librariesReady = true))
    }

    @Test
    fun removedLibraryFallsBackToHomeForBothSelectionAndCascade() {
        val nav = TvLiveNavigation()
        for (target in listOf(
            TvLiveNavigation.Target.Root(movies),
            TvLiveNavigation.Target.Panel(TvTopMenuPanel.Root(movies)),
        )) {
            nav.pending = target
            assertEquals(TvLiveNavigation.Target.Root(TvRootDestination.Home), nav.takePending(defaults, librariesReady = true))
        }
    }
}
