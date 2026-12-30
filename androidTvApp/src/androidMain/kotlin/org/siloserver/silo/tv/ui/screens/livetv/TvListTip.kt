package org.siloserver.silo.tv.ui.screens.livetv

import android.content.Context
import androidx.core.content.edit

/**
 * The tip about holding Up or Down, for each profile on this TV. It goes once
 * the shortcut has opened the list a few times, or the viewer hides it.
 */
internal class TvListTip(context: Context, private val owner: () -> String?) {
    private val prefs = context.applicationContext.getSharedPreferences("silo_live_tv_tip", Context.MODE_PRIVATE)

    val isNeeded: Boolean get() = owner()?.let { prefs.getInt(it, 0) < HOLDS } == true

    fun noteHold() = save { it + 1 }

    fun hide() = save { HOLDS }

    private fun save(change: (Int) -> Int) {
        val key = owner() ?: return
        if (isNeeded) prefs.edit { putInt(key, change(prefs.getInt(key, 0))) }
    }

    private companion object {
        /** One or two holds can be slow presses. */
        const val HOLDS = 3
    }
}
