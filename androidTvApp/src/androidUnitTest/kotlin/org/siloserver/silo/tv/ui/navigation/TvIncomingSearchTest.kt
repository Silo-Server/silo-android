package org.siloserver.silo.tv.ui.navigation

import android.app.Application
import android.net.Uri
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TvIncomingSearchTest {
    private val adult = TvViewer(serverId = "server", accountId = "account", profileId = "adult")
    private val child = adult.copy(profileId = "child")
    private val nobody = adult.copy(profileId = null)

    @Test
    fun anotherViewerNeverGetsTheSearch() {
        assertEquals(TvSearchStep.Drop, step(askedBy = adult, viewer = child))
        assertEquals(TvSearchStep.Drop, step(askedBy = adult, viewer = nobody, choosingProfile = true))
        assertEquals(TvSearchStep.Drop, step(askedBy = nobody, viewer = child.copy(accountId = "other")))
    }

    @Test
    fun aRecreatedSiloRepeatsOnlyASearchThatStillWaits() {
        val search = Uri.parse("silo://search?q=first")
        val title = Uri.parse("silo://item/1")

        assertEquals(search, tvLinkAtCreation(search, recreated = false, waitingSearch = null))
        assertNull(tvLinkAtCreation(search, recreated = true, waitingSearch = null))
        assertEquals(
            Uri.parse("silo://search?q=second"),
            tvLinkAtCreation(search, recreated = true, waitingSearch = "silo://search?q=second"),
        )
        assertEquals(title, tvLinkAtCreation(title, recreated = true, waitingSearch = null))
    }

    @Test
    fun aSearchClosesThePlayerThenWaitsForThePhoneToLetGo() {
        assertEquals(TvSearchStep.ClosePlayer, step(route = TvRoute.Player.ROUTE, phoneInCharge = true))
        assertEquals(TvSearchStep.Wait, step(route = TvRoute.ItemDetail.ROUTE, phoneInCharge = true))
        assertEquals(TvSearchStep.Wait, step(route = TvRoute.Main.route, phoneInCharge = true))
        assertEquals(TvSearchStep.Open, step(route = TvRoute.Main.route, phoneInCharge = false))
    }

    private fun step(
        askedBy: TvViewer = adult,
        viewer: TvViewer = adult,
        choosingProfile: Boolean = false,
        route: String = TvRoute.Main.route,
        phoneInCharge: Boolean = false,
    ) = tvSearchStep(
        arrival = TvSearchArrival(link = "silo://search?q=first", viewer = askedBy, playerEntryId = "player"),
        viewer = viewer,
        choosingProfile = choosingProfile,
        route = route,
        entryId = "player",
        partyPlayerOpen = false,
        phoneInCharge = phoneInCharge,
    )
}
