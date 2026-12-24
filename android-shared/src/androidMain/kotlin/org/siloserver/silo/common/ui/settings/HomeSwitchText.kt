package org.siloserver.silo.common.ui.settings

import androidx.annotation.StringRes
import org.siloserver.silo.common.R
import org.siloserver.silo.viewmodel.HomeSwitch

@get:StringRes
val HomeSwitch.label: Int
    get() = when (this) {
        HomeSwitch.NewReleasesFirst -> R.string.home_customize_newReleasesFirst
        HomeSwitch.HideWatchedItems -> R.string.home_customize_hideWatchedItems
    }

@get:StringRes
val HomeSwitch.description: Int
    get() = when (this) {
        HomeSwitch.NewReleasesFirst -> R.string.home_customize_newReleasesFirstBody
        HomeSwitch.HideWatchedItems -> R.string.home_customize_hideWatchedItemsBody
    }
