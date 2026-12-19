package org.siloserver.silo.android.ui.navigation

import org.siloserver.silo.issues.isIssueRoute

private val NOTIFICATION_ITEM_DETAIL_ROUTE = Regex("""^item/[^/?#]+$""")

internal fun notificationNavigationRouteOrNull(rawRoute: String?): String? {
    val route = rawRoute?.trim().orEmpty()
    return when {
        route == Route.Inbox.route || isIssueRoute(route) -> route
        NOTIFICATION_ITEM_DETAIL_ROUTE.matches(route) -> route
        else -> null
    }
}
