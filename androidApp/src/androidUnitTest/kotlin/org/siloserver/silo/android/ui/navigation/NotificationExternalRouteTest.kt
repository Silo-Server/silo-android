package org.siloserver.silo.android.ui.navigation

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * A notification route is only honoured if it says whose it is.
 *
 * Missing extras used to produce `Identity(null, null)`, which matches every
 * identity — so the route ran against whoever happened to be signed in. Two
 * ways that arrives: a notification posted by a build from before the extras
 * existed, and an explicit Intent crafted against the exported Activity.
 */
class NotificationExternalRouteTest {

    @Test
    fun `a fully attributed notification is accepted`() {
        assertEquals(
            "item/abc" to ExternalRouteScope.Identity(serverId = "server-a", profileId = "kids"),
            notificationExternalRouteOrNull(
                route = "item/abc",
                serverId = "server-a",
                profileId = "kids",
            ),
        )
    }

    /** Half an identity is worse than none — the missing half is a wildcard. */
    @Test
    fun `a half attributed notification is rejected`() {
        assertNull(
            notificationExternalRouteOrNull(
                route = "item/abc",
                serverId = "server-a",
                profileId = null,
            ),
        )
        assertNull(
            notificationExternalRouteOrNull(
                route = "item/abc",
                serverId = null,
                profileId = "kids",
            ),
        )
    }
}
