package org.siloserver.silo.android.ui.navigation

import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ExternalRouteNavigationTest {
    @Test
    fun contentRouteWaitsForAuthenticationAndIsDeliveredOnce() = runTest {
        val events = mutableListOf<String>()
        val destinations = flow {
            emit(Route.Login.route)
            emit(Route.ProfileSelection.route)
            emit(Route.Home.route)
            error("external-route collector remained active after the eligible destination")
        }

        consumeExternalRouteOnce(
            pendingExternalRoute = ExternalRouteRequest(
                generation = 1,
                route = "player/movie-tmdb-463015",
            ),
            currentDestinationRoutes = destinations,
            navigate = { route -> events += "navigate:$route" },
            onConsumed = { request -> events += "consumed:${request.generation}" },
        )

        assertEquals(
            listOf("navigate:player/movie-tmdb-463015", "consumed:1"),
            events,
        )
    }

    /**
     * A notification PendingIntent can be tapped days after it was posted, and
     * several profile switches later. Its route means something different — or
     * nothing — under another identity, so the scope is re-checked at delivery
     * and a mismatch must not navigate.
     */
    @Test
    fun aRequestWhoseServerNoLongerMatchesIsNotDelivered() = runTest {
        val request = ExternalRouteRequestFactory()
            .create(
                route = "inbox",
                scope = ExternalRouteScope.Identity(serverId = "server-b", profileId = "kids"),
            )
        var navigated: String? = null
        var consumed = 0

        consumeExternalRouteOnce(
            pendingExternalRoute = request,
            currentDestinationRoutes = flowOf("home"),
            isStillValidForScope = { false },
            navigate = { navigated = it },
            onConsumed = { consumed++ },
        )

        assertNull(navigated, "a notification must never act on a different profile's session")
        // Still consumed: leaving it queued would only let it fire later, at an
        // equally wrong moment.
        assertEquals(1, consumed)
    }

    // --- identity scope matching ---

    /** A fully-specified notification scope must match both components. */
    @Test
    fun aFullyPinnedScopeRequiresBothComponents() {
        val scope = ExternalRouteScope.Identity(serverId = "server-a", profileId = "kids")

        assertTrue(scope.matches(serverId = "server-a", profileId = "kids", identityGeneration = null))
        assertFalse(scope.matches(serverId = "server-a", profileId = "adults", identityGeneration = null))
        assertFalse(scope.matches(serverId = "server-b", profileId = "kids", identityGeneration = null))
    }

    /**
     * Signing out and back into the SAME account is a new session, and a route
     * authored for the old one must not act on it. Ids alone cannot see that;
     * only the generation can.
     */
    @Test
    fun aScopePinnedToAGenerationDoesNotMatchALaterSession() {
        val scope = ExternalRouteScope.Identity(
            serverId = "server-a",
            profileId = "kids",
            identityGeneration = 7L,
        )

        assertTrue(
            scope.matches(serverId = "server-a", profileId = "kids", identityGeneration = 7L),
        )
        assertFalse(
            scope.matches(serverId = "server-a", profileId = "kids", identityGeneration = 8L),
        )
    }
}
