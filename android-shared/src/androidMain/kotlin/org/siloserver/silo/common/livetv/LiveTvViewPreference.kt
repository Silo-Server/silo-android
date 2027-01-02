package org.siloserver.silo.common.livetv

import android.content.Context
import androidx.core.content.edit
import org.siloserver.silo.livetv.GuideColor
import org.siloserver.silo.livetv.GuideColorPreference
import org.siloserver.silo.livetv.GuideView
import org.siloserver.silo.livetv.GuideViewPreference

/**
 * Keeps the Live TV view last chosen on this device (On Now or Full Guide).
 * It is a habit of the screen in front of the viewer, not of a profile, so it
 * is not a server setting and survives a profile switch.
 */
class DeviceGuideViewPreference(context: Context) : GuideViewPreference {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    override fun read(): GuideView? = GuideView.fromKey(prefs.getString(KEY_VIEW, null))

    override fun write(view: GuideView) {
        prefs.edit { putString(KEY_VIEW, view.key) }
    }

    private companion object {
        const val PREFS = "silo_live_tv"
        const val KEY_VIEW = "guide_view"
    }
}

/**
 * Keeps what the guide is colored by on this device, for each server and profile.
 * [owner] names the two, or is null when nobody is signed in.
 */
class DeviceGuideColorPreference(context: Context, private val owner: () -> String?) : GuideColorPreference {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    override fun read(): GuideColor = GuideColor.fromKey(owner()?.let { prefs.getString(it, null) })

    override fun write(color: GuideColor) {
        val key = owner() ?: return
        prefs.edit { putString(key, color.key) }
    }

    private companion object {
        const val PREFS = "silo_live_tv_guide_color"
    }
}
