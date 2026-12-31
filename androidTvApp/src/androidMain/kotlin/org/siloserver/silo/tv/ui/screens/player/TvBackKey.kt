package org.siloserver.silo.tv.ui.screens.player

import android.os.Build
import android.view.KeyEvent

/**
 * Before Android 16, Back reaches the app as a key, and what has focus takes it
 * first: a list gives up its focus and nothing else happens. Here the whole
 * press goes to the back handlers, on its release, as the system does later.
 */
internal class TvBackKey(
    private val comesAsKey: Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.BAKLAVA,
    private val onBack: () -> Unit,
) {
    private var pressed: Long? = null

    fun handle(key: Int, action: Int, downTime: Long, canceled: Boolean): Boolean {
        if (!comesAsKey || key != KeyEvent.KEYCODE_BACK) return false
        if (action == KeyEvent.ACTION_DOWN) {
            pressed = downTime
        } else if (pressed == downTime) {
            pressed = null
            if (!canceled) onBack()
        }
        return true
    }
}
