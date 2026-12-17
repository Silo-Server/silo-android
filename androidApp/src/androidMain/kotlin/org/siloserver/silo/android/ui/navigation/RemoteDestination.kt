package org.siloserver.silo.android.ui.navigation

import android.app.Dialog
import android.view.KeyEvent
import android.view.WindowManager
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.compose.dialog
import org.koin.compose.koinInject
import org.siloserver.silo.android.cast.SiloCastController
import org.siloserver.silo.android.ui.screens.cast.SiloCastRemoteScreen

/** Keep the source page visible throughout the drag. The remote owns the exit motion. */
internal fun NavGraphBuilder.remoteDestination(navController: NavHostController) {
    dialog(
        route = Route.SiloCastRemote.route,
        dialogProperties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) { entry ->
        val controller = koinInject<SiloCastController>()
        val view = LocalView.current
        DisposableEffect(view, controller) {
            val window = (view as? DialogWindowProvider)?.window
                ?: (view.parent as? DialogWindowProvider)?.window
            window?.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            window?.setWindowAnimations(0)

            // The dialog now has input focus. Keep volume repeats and key releases
            // with the same TV controls that handled them in the activity.
            val dialog = window?.callback as? Dialog
            dialog?.setOnKeyListener { _, keyCode, event ->
                val step = when (keyCode) {
                    KeyEvent.KEYCODE_VOLUME_UP -> 1
                    KeyEvent.KEYCODE_VOLUME_DOWN -> -1
                    else -> return@setOnKeyListener false
                }
                if (event.action == KeyEvent.ACTION_DOWN) controller.stepVolumeOptimistic(step)
                else controller.shouldInterceptHardwareVolumeKeys()
            }
            onDispose { dialog?.setOnKeyListener(null) }
        }
        SiloCastRemoteScreen(
            controller = controller,
            onBack = {
                // The TV can end the session while a dismissal is settling.
                if (navController.currentBackStackEntry?.id == entry.id) navController.popBackStack()
            },
        )
    }
}
