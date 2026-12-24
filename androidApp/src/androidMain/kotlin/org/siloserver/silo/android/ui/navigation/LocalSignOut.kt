package org.siloserver.silo.android.ui.navigation

import androidx.compose.runtime.staticCompositionLocalOf

/**
 * Signs the active account out ([org.siloserver.silo.android.auth.SignOutViewModel])
 * and then opens sign-in, or Change Account while another account has a
 * session, whatever page is on screen by then. True also removes the server.
 */
val LocalSignOut = staticCompositionLocalOf<(removeServer: Boolean) -> Unit> { {} }
