package org.siloserver.silo.common.downloads

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/**
 * Keeps monitored series downloading while the app is closed. The request names
 * no server or profile: a run syncs whichever is active when it fires, so a
 * switch never needs a reschedule.
 */
class DownloadSubscriptionWorker(
    appContext: Context,
    params: WorkerParameters,
    private val monitors: SeriesMonitors,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        // Monitors made on another device are found when the app opens.
        if (!monitors.hasAny()) return Result.success()
        return if (monitors.sync() || runAttemptCount >= MAX_RETRIES) Result.success() else Result.retry()
    }

    companion object {
        private const val PERIODIC_UNIQUE_NAME = "download-subscriptions-periodic"

        /** The Apple apps' interval: episodes arrive on a release schedule, not minute by minute. */
        private const val PERIODIC_INTERVAL_HOURS = 4L

        /** After these the next period tries again. */
        private const val MAX_RETRIES = 3

        private const val NOW_UNIQUE_NAME = "download-subscriptions-now"
        private const val WIFI_UNIQUE_NAME = "download-subscriptions-wifi"

        /** Syncs once, as soon as there is a network, or Wi-Fi if [onWifi], also if the app is closed meanwhile. */
        fun syncSoon(context: Context, onWifi: Boolean) {
            val request = OneTimeWorkRequestBuilder<DownloadSubscriptionWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(DownloadWorker.networkRule(onWifi)).build())
                .build()
            val work = WorkManager.getInstance(context.applicationContext)
            if (onWifi) {
                work.enqueueUniqueWork(WIFI_UNIQUE_NAME, ExistingWorkPolicy.KEEP, request)
            } else {
                // Appended, so a change made while a sync runs gets one of its own.
                work.enqueueUniqueWork(NOW_UNIQUE_NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
            }
        }

        /** Lets a sync that waits for Wi-Fi run on any network, once mobile data is allowed. Blocks; does nothing when none waits. */
        fun stopWaitingForWifi(context: Context) {
            val work = WorkManager.getInstance(context.applicationContext)
            if (work.getWorkInfosForUniqueWork(WIFI_UNIQUE_NAME).get().none { it.state == WorkInfo.State.ENQUEUED }) return
            syncSoon(context, onWifi = false)
            work.cancelUniqueWork(WIFI_UNIQUE_NAME)
        }

        fun enqueuePeriodic(context: Context) {
            val request = PeriodicWorkRequestBuilder<DownloadSubscriptionWorker>(
                PERIODIC_INTERVAL_HOURS, TimeUnit.HOURS,
            )
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build(),
                )
                .build()
            // UPDATE moves installs from the earlier interval and keeps the time already waited.
            WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                PERIODIC_UNIQUE_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                request,
            )
        }
    }
}
