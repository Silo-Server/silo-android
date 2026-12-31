package org.siloserver.silo.common.livetv

import android.content.Context
import androidx.core.content.edit
import org.siloserver.silo.livetv.RecentChannelIds

/**
 * Keeps the channels watched last on this device, for each server and profile.
 * [owner] names the two, or is null when nobody is signed in.
 */
class DeviceRecentChannels(context: Context, private val owner: () -> String?) : RecentChannelIds {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    override fun load(): List<String> =
        owner()?.let { prefs.getString(it, null) }?.split('\n')?.filter { it.isNotEmpty() }.orEmpty()

    override fun save(ids: List<String>) {
        val key = owner() ?: return
        prefs.edit { putString(key, ids.joinToString("\n")) }
    }

    private companion object {
        const val PREFS = "silo_live_tv_recent"
    }
}
