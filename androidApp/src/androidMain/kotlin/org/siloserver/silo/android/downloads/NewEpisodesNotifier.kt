package org.siloserver.silo.android.downloads

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import org.siloserver.silo.common.R
import org.siloserver.silo.common.i18n.AppLocales
import org.siloserver.silo.common.i18n.LocaleFormat

/** Says that monitoring queued new episodes: one notification for each sync, not for each episode. */
class NewEpisodesNotifier(private val context: Context) {
    fun episodesQueued(count: Int, seriesTitles: Set<String>) {
        // Before Android 13 this answers whether the app's notifications are on.
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val text = AppLocales.wrap(context)
        createChannel(text)
        val series = seriesTitles.singleOrNull()
        val body = if (series != null) {
            text.resources.getQuantityString(R.plurals.downloads_notification_newEpisodesOfSeries, count, count, LocaleFormat.integer(count), series)
        } else {
            text.resources.getQuantityString(R.plurals.downloads_notification_newEpisodes, count, count, LocaleFormat.integer(count))
        }
        val open = PendingIntent.getActivity(
            context, 0,
            Intent(Intent.ACTION_VIEW, Uri.parse("silo://downloads")).setPackage(context.packageName)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(text.getString(R.string.downloads_monitored_title))
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()
        runCatching { NotificationManagerCompat.from(context).notify(CHANNEL_ID, NOTIFICATION_ID, notification) }
    }

    fun clear() = NotificationManagerCompat.from(context).cancel(CHANNEL_ID, NOTIFICATION_ID)

    // Created again on every post, so its name follows the app language.
    private fun createChannel(text: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(
            CHANNEL_ID, text.getString(R.string.downloads_notification_resultsChannelName), NotificationManager.IMPORTANCE_DEFAULT,
        ).apply { description = text.getString(R.string.downloads_notification_resultsChannelDescription) }
        context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
    }

    private companion object {
        const val CHANNEL_ID = "silo_download_results"
        const val NOTIFICATION_ID = 1
    }
}
