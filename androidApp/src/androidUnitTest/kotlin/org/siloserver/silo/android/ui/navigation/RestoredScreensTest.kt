package org.siloserver.silo.android.ui.navigation

import android.app.Application
import kotlin.test.Test
import kotlin.test.assertEquals
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.repository.SavedServerCheck
import org.siloserver.silo.repository.ServerRecoveryReason

/** Android ended Silo in the background and brought its screens back over what the new launch chose. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class RestoredScreensTest {
    private val picker = Route.ProfileSelection.route
    private val brokenServer = Route.ServerRecovery(SavedServerCheck.Recovery("home", ServerRecoveryReason.NeedsSetup)).route

    /** Whoever comes next must not see the previous profile, whether or not its server still works. */
    @Test
    fun thePreviousProfilesScreensGoOnceTheLaunchClosedIt() {
        for (restored in listOf(Route.Home.route, Route.ItemDetail.ROUTE)) {
            assertEquals(picker, over(picker, restored))
            assertEquals(Route.ChangeAccount().route, over(Route.ChangeAccount.ROUTE, restored))
            assertEquals(brokenServer, over(brokenServer, restored))
        }
        assertEquals(picker, over(picker, Route.ServerList.route, tabBeneath = true))
        assertEquals(brokenServer, over(brokenServer, Route.ServerList.route, tabBeneath = true))
    }

    private fun over(startDestination: String, restoredRoute: String, tabBeneath: Boolean = false) = routeOverRestoredScreens(
        startDestination,
        restoredRoute,
        isStartDestination = false,
        tabBeneath = tabBeneath,
        hasSession = true,
        hasProfile = false,
    )
}
