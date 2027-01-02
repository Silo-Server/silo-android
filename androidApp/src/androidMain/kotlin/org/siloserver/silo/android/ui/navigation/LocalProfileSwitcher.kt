package org.siloserver.silo.android.ui.navigation

import androidx.compose.runtime.staticCompositionLocalOf

/** Opens the profile and account switcher over the screen the profile menu is on. */
val LocalProfileSwitcher = staticCompositionLocalOf<() -> Unit> { {} }
