package org.siloserver.silo.common.livetv

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import org.siloserver.silo.livetv.LiveTvStore

/**
 * Tells Live TV when the device's clock is set. A channel's live point and the
 * end of its slot are timed against that clock from the last tune's answer, so
 * a step moves both until the server is asked again; the store's listeners ask.
 *
 * Registered once per process by each app, for the life of the process.
 */
fun watchDeviceClockForLiveTv(context: Context, store: LiveTvStore) {
    val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_TIME_CHANGED) store.deviceClockChanged()
        }
    }
    ContextCompat.registerReceiver(
        context.applicationContext,
        receiver,
        IntentFilter(Intent.ACTION_TIME_CHANGED),
        ContextCompat.RECEIVER_NOT_EXPORTED,
    )
}
