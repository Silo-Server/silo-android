package org.siloserver.silo.android.ui.navigation

import android.app.Application
import android.content.Intent
import android.net.Uri
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.siloserver.silo.android.MainActivity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class LiveTvRoutesTest {
    @Test
    fun liveTvLinksOpenTheGuideOrAChannel() {
        // `live-tv` is the older name, which saved links and shortcuts still use.
        // A profile without Live TV still lands on these screens, which say so.
        for (name in listOf("live", "live-tv")) {
            assertEquals(Route.LiveTv.route, contentDeepLinkRouteOrNull("silo://$name"))
            assertEquals(Route.LiveTvChannel("ch 8/x").route, contentDeepLinkRouteOrNull("silo://$name/ch%208%2Fx"))
            for (link in listOf("silo://$name", "silo://$name/ch%208%2Fx")) {
                assertEquals(listOf(MainActivity::class.java.name), activitiesAndroidOffersFor(link), link)
            }
        }
        assertNull(contentDeepLinkRouteOrNull("silo://lively"))
        assertEquals(emptyList(), activitiesAndroidOffersFor("silo://lively"))
        assertEquals("live_tv/watch?channelId=ch%208%2Fx", Route.LiveTvChannel("ch 8/x").route)
        assertEquals("live_tv/watch", Route.LiveTvChannel(null).route)
    }

    private fun activitiesAndroidOffersFor(link: String): List<String> {
        val view = Intent(Intent.ACTION_VIEW, Uri.parse(link)).addCategory(Intent.CATEGORY_BROWSABLE)
        return RuntimeEnvironment.getApplication().packageManager.queryIntentActivities(view, 0)
            .map { it.activityInfo.name }
    }

    @Test
    fun aLinkToAChannelGoesToTheViewerThatPlaysOne() {
        val link = Route.LiveTvChannel("ch 8/x").route
        for (page in listOf(Route.LiveTv.route, Route.LiveTvChannel.ROUTE)) {
            assertEquals("ch 8/x", channelForOpenViewer(page, link, livePlayback = true))
            // Nothing plays there: the link opens its page.
            assertNull(channelForOpenViewer(page, link, livePlayback = false))
            assertNull(channelForOpenViewer(page, Route.LiveTvChannel(null).route, livePlayback = true))
            assertNull(channelForOpenViewer(page, Route.ItemDetail("film").route, livePlayback = true))
        }
        assertNull(channelForOpenViewer(Route.Home.route, link, livePlayback = true))
        assertNull(channelForOpenViewer(null, link, livePlayback = true))
    }

    @Test
    fun closingTheDockReleasesTheProfilePromptOnBothLiveRoutes() {
        for (route in listOf(Route.LiveTv.route, Route.LiveTvChannel.ROUTE)) {
            assertNull(profilePromptRoute(route, livePlayback = true))
            assertEquals(route, profilePromptRoute(route, livePlayback = false))
        }
        assertEquals(Route.Home.route, profilePromptRoute(Route.Home.route, livePlayback = true))
    }

    @Test
    fun externalChannelPlaybackRequiresLeavingTheParty() {
        assertEquals(true, requiresSoloPlaybackGuard(Route.LiveTvChannel("ch 8/x").route))
        assertEquals(false, requiresSoloPlaybackGuard(Route.LiveTv.route))
        assertEquals(false, requiresSoloPlaybackGuard("player/item?roomId=room"))
    }
}
