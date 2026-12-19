package org.siloserver.silo.android.ui.navigation

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class NotificationNavigationRoutesTest {
    @Test
    fun notificationRoutesAllowOnlyInboxItemDetailsAndIssues() {
        assertEquals(Route.Inbox.route, notificationNavigationRouteOrNull(Route.Inbox.route))
        assertEquals("item/123", notificationNavigationRouteOrNull(" item/123 "))

        assertEquals("issues", notificationNavigationRouteOrNull("issues"))
        assertEquals("issues/report-1", notificationNavigationRouteOrNull("issues/report-1"))
        for (id in listOf("", "..", "a/b", "a?b", "a#b", "%2F", "a%252fb", "a b")) {
            assertNull(notificationNavigationRouteOrNull("issues/$id"))
        }
        assertNull(notificationNavigationRouteOrNull(null))
        assertNull(notificationNavigationRouteOrNull(""))
        assertNull(notificationNavigationRouteOrNull(Route.Requests.route))
        assertNull(notificationNavigationRouteOrNull(Route.MyRequests.route))
        assertNull(notificationNavigationRouteOrNull("player/123"))
        assertNull(notificationNavigationRouteOrNull("watch_together"))
        assertNull(notificationNavigationRouteOrNull("item/"))
        assertNull(notificationNavigationRouteOrNull("item/123/extra"))
        assertNull(notificationNavigationRouteOrNull("item/123?seasonNumber=1"))
    }
}
