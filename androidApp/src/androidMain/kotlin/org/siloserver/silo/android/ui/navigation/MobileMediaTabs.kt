package org.siloserver.silo.android.ui.navigation

import android.content.Context
import androidx.compose.runtime.staticCompositionLocalOf
import org.siloserver.silo.common.emby.MediaServersActivity
import org.siloserver.silo.common.plus.PlusOtherServers
import org.siloserver.silo.common.plugins.PluginAppsActivity
import org.siloserver.silo.model.navigation.MediaModeCapabilities

/** Silo+ tabs that open their own screen instead of a tab page. */
val Tab.isPlusScreen: Boolean
    get() = this == Tab.LiveTv || this == Tab.MediaServers || this == Tab.Media

/** Opens a Silo+ screen tab. */
fun Tab.openPlusScreen(context: Context) {
    when (this) {
        Tab.LiveTv -> PluginAppsActivity.startLiveTv(context)
        Tab.MediaServers -> MediaServersActivity.start(context)
        // Media opens the Emby, Jellyfin or Plex library used last, or the
        // sign-in list while none is signed in.
        Tab.Media -> PlusOtherServers.preferredKind(context)
            ?.let { MediaServersActivity.open(context, it) }
            ?: MediaServersActivity.start(context)
        else -> Unit
    }
}

/**
 * Silo+ bottom bar: Home · Libraries · Live TV · Servers · Media. For You,
 * Calendar and Downloads move to the profile menu; while one of them is open
 * (or the app starts offline on Downloads) it shows in the bar too, so the
 * bar always has the current page.
 */
fun plusBarTabs(current: Tab): List<Tab> = buildList {
    add(Tab.Home)
    add(Tab.Libraries)
    add(Tab.LiveTv)
    add(Tab.MediaServers)
    add(Tab.Media)
    if (current == Tab.ForYou || current == Tab.Calendar || current == Tab.Downloads) add(current)
}

/** Opens a tab page (For You, Calendar, Downloads) from outside the bar; null outside the tab shell. */
val LocalOpenTab = staticCompositionLocalOf<((Tab) -> Unit)?> { null }

val Tab.isUtilityTab: Boolean
    get() = this == Tab.Downloads

// Apple-aligned shell: Home · Libraries · For You · Calendar, plus a Downloads
// tab only when the user has downloads. There is no per-media-type tab —
// library content (video / audio / reading) is reached through the Libraries picker.
fun visibleMobileTabs(
    @Suppress("UNUSED_PARAMETER") capabilities: MediaModeCapabilities,
    @Suppress("UNUSED_PARAMETER") showDownloads: Boolean,
): List<Tab> = buildList {
    add(Tab.Home)
    add(Tab.Libraries)
    add(Tab.ForYou)
    add(Tab.Calendar)
    // Keep Downloads present from the first authenticated frame. Capability
    // and local-record hydration may finish later, but navigation must not
    // shift underneath the user while that optional data arrives.
    add(Tab.Downloads)
}

fun fallbackMobileTab(
    visibleTabs: List<Tab>,
    defaultTab: Tab,
): Tab? {
    if (defaultTab in visibleTabs) return defaultTab
    return visibleTabs.firstOrNull { !it.isUtilityTab } ?: visibleTabs.firstOrNull()
}
