package org.siloserver.silo.network

import android.content.Context
import android.os.SystemClock
import android.provider.Settings

class AndroidDeviceClock(context: Context) : DeviceClock {
    /** The system counts its boots since Android 7. The number can't change while the app runs. */
    private val boot = runCatching { Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT) }.getOrNull()

    override fun now() = DeviceMoment(System.currentTimeMillis(), SystemClock.elapsedRealtime(), boot)
}
