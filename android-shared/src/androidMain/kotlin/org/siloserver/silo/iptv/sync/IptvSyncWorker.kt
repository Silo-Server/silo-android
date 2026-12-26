package org.siloserver.silo.iptv.sync

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import org.koin.core.context.GlobalContext
import org.siloserver.silo.iptv.repository.IptvRepository
import java.util.concurrent.TimeUnit

/**
 * Low-priority background sync worker for IPTV channels and XMLTV EPG.
 *
 * Uses the default `(Context, WorkerParameters)` constructor and pulls
 * [IptvRepository] via Koin's [GlobalContext], so it works automatically
 * without editing upstream `AppWorkerFactory` or `TvWorkerFactory`.
 */
class IptvSyncWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val repo = GlobalContext.getOrNull()?.getOrNull<IptvRepository>() ?: return Result.success()
        return runCatching {
            repo.syncIfDue()
            Result.success()
        }.getOrElse {
            Result.retry()
        }
    }

    companion object {
        private const val UNIQUE_WORK_NAME = "silo_iptv_periodic_sync"

        fun schedule(context: Context, repeatHours: Long = 6L) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val request = PeriodicWorkRequestBuilder<IptvSyncWorker>(
                repeatHours.coerceAtLeast(6L),
                TimeUnit.HOURS,
            )
                .setConstraints(constraints)
                .build()
            runCatching {
                WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                    UNIQUE_WORK_NAME,
                    ExistingPeriodicWorkPolicy.KEEP,
                    request,
                )
            }
        }
    }
}
