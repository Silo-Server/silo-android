package org.siloserver.silo.android.ui.navigation

import org.siloserver.silo.model.navigation.MediaModeCapabilities

val Tab.isUtilityTab: Boolean
    get() = this == Tab.Downloads

// Apple-aligned shell: Home · Libraries · For You · Calendar · Live · Downloads.
// There is no per-media-type tab — library content (video / audio / reading) is
// reached through the Libraries picker.
fun visibleMobileTabs(
    @Suppress("UNUSED_PARAMETER") capabilities: MediaModeCapabilities,
    @Suppress("UNUSED_PARAMETER") showDownloads: Boolean,
    /** This profile has Live TV on this server. */
    showLiveTv: Boolean,
    /** A tablet or an open foldable. A phone's bar holds five tabs, so there Live takes Calendar's place
     *  and Calendar moves to the profile menu, as on iPhone. */
    hasRoomForSixTabs: Boolean,
): List<Tab> = buildList {
    add(Tab.Home)
    add(Tab.Libraries)
    add(Tab.ForYou)
    if (!showLiveTv || hasRoomForSixTabs) add(Tab.Calendar)
    if (showLiveTv) add(Tab.LiveTv)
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
