package org.siloserver.silo.android.downloads

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.siloserver.silo.android.ui.screens.detail.titleId
import org.siloserver.silo.common.R
import org.siloserver.silo.common.downloads.DownloadEnqueuer
import org.siloserver.silo.common.downloads.DownloadFailure
import org.siloserver.silo.common.downloads.downloadOwner
import org.siloserver.silo.common.downloads.mayNameDownloads
import org.siloserver.silo.common.i18n.AppLocales
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.model.catalog.EpisodeCodeStyle
import org.siloserver.silo.model.catalog.EpisodeLabel
import org.siloserver.silo.model.download.DownloadMediaType
import org.siloserver.silo.model.download.DownloadSidecar
import org.siloserver.silo.network.ServerRegistry
import java.util.UUID

/**
 * Says that downloads finished or failed, and that monitoring queued new episodes.
 *
 * Results of one kind add up in one notification: it alerts once, then counts on
 * silently until the viewer opens or dismisses it. The notification on screen holds
 * the count, so it is right after Android ended the app in between, too.
 */
class DownloadNotifier(private val context: Context, private val registry: ServerRegistry) {
    private enum class Kind(val id: Int, val icon: Int) {
        Completed(2, android.R.drawable.stat_sys_download_done),
        Failed(3, android.R.drawable.stat_notify_error),
    }

    /** One title in a notification ([titleKey]). [body] is the text when it is the only one. [name] is empty when it may not be named. */
    private class Entry(val key: String, val name: String = "", val body: String = "")
    private class Posted(val entries: List<Entry>, val atMs: Long)

    private val manager = NotificationManagerCompat.from(context)
    private val lastPosted = mutableMapOf<Kind, Posted>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** One notification for each sync, not for each episode. */
    fun episodesQueued(count: Int, seriesTitles: Set<String>) {
        if (!manager.areNotificationsEnabled()) return
        val text = AppLocales.wrap(context)
        val series = seriesTitles.singleOrNull()
        val body = if (series != null) {
            text.resources.getQuantityString(R.plurals.downloads_notification_newEpisodesOfSeries, count, count, LocaleFormat.integer(count), series)
        } else {
            text.count(R.plurals.downloads_notification_newEpisodes, count)
        }
        post(NEW_EPISODES_ID, builder(android.R.drawable.stat_sys_download_done, text.getString(R.string.downloads_monitored_title), body).build())
    }

    /** [failure] is null for a download that finished. Says nothing once someone else uses the app. */
    @Synchronized
    fun ended(owner: DownloadEnqueuer.CancelScope, download: DownloadSidecar, failure: DownloadFailure?) {
        if (registry.activeEntry.value.downloadOwner() != owner || !manager.areNotificationsEnabled()) return
        val text = AppLocales.wrap(context)
        val key = titleKey(owner, download)
        val entry = if (registry.mayNameDownloads(owner)) text.entryOf(key, download, failure)
            else Entry(key, body = failure?.let { text.getString(it.message) }.orEmpty())
        val kind = if (failure == null) Kind.Completed else Kind.Failed
        // Newest first: only the first lines fit.
        show(kind, listOf(entry) + shown(kind).filter { it.key != key }, text)
        if (kind == Kind.Completed) {
            // It failed before, and a retry finished it.
            val failed = shown(Kind.Failed)
            val stillFailed = failed.filter { it.key != key }
            if (stillFailed.size < failed.size) show(Kind.Failed, stillFailed, text)
        }
    }

    /** Takes away what was posted, for someone who may not read it. */
    @Synchronized
    fun clear() {
        // Android takes a moment to cancel. Until then the next result must not read the old names back.
        val now = SystemClock.elapsedRealtime()
        Kind.entries.forEach { lastPosted[it] = Posted(emptyList(), now) }
        (Kind.entries.map { it.id } + NEW_EPISODES_ID).forEach { manager.cancel(CHANNEL_ID, it) }
    }

    private fun show(kind: Kind, entries: List<Entry>, text: Context) {
        lastPosted[kind] = Posted(entries, SystemClock.elapsedRealtime())
        if (entries.isEmpty()) return manager.cancel(CHANNEL_ID, kind.id)
        val names = entries.map { it.name }.filter { it.isNotEmpty() }
        val title = when {
            kind == Kind.Failed -> text.count(R.plurals.downloads_notification_failedCount, entries.size)
            entries.size == 1 -> text.getString(R.string.downloads_activity_completedOne)
            else -> text.count(R.plurals.downloads_activity_completed, entries.size)
        }
        val builder = builder(kind.icon, title, entries.singleOrNull()?.body ?: names.joinToString(" · "))
            .setOnlyAlertOnce(true)
            .addExtras(Bundle().apply {
                putStringArray(EXTRA_KEYS, entries.map { it.key }.toTypedArray())
                putStringArray(EXTRA_NAMES, entries.map { it.name }.toTypedArray())
                putStringArray(EXTRA_BODIES, entries.map { it.body }.toTypedArray())
            })
        if (entries.size > 1 && names.isNotEmpty()) {
            builder.setStyle(NotificationCompat.InboxStyle().also { style -> names.take(MAX_LINES).forEach(style::addLine) })
        }
        post(kind.id, builder.build())
        scope.launch {
            delay(LISTED_AFTER_MS)
            postAgainIfDropped(kind)
        }
    }

    /**
     * Android drops updates while an app posts more than a few a second, and the progress
     * of running downloads does. The last result of a season would then never be counted.
     */
    @Synchronized
    private fun postAgainIfDropped(kind: Kind) {
        val posted = lastPosted[kind]?.entries ?: return
        // Not listed at all: the viewer opened or dismissed it.
        val listed = listed(kind) ?: return
        if (listed.map { it.key } != posted.map { it.key }) show(kind, posted, AppLocales.wrap(context))
    }

    /** What the notification names now. Just after a post that is what was posted: Android takes a moment, or drops it. */
    private fun shown(kind: Kind): List<Entry> =
        lastPosted[kind]?.takeIf { SystemClock.elapsedRealtime() - it.atMs < 2 * LISTED_AFTER_MS }?.entries
            ?: listed(kind).orEmpty()

    private fun listed(kind: Kind): List<Entry>? {
        val extras = manager.activeNotifications.firstOrNull { it.tag == CHANNEL_ID && it.id == kind.id }?.notification?.extras ?: return null
        val names = extras.getStringArray(EXTRA_NAMES).orEmpty()
        val bodies = extras.getStringArray(EXTRA_BODIES).orEmpty()
        return extras.getStringArray(EXTRA_KEYS).orEmpty().mapIndexed { i, key ->
            Entry(key, names.getOrNull(i).orEmpty(), bodies.getOrNull(i).orEmpty())
        }
    }

    private fun Context.count(plural: Int, count: Int): String =
        resources.getQuantityString(plural, count, count, LocaleFormat.integer(count))

    /**
     * The same for every download of a title: a retry in another quality is a new download.
     * Other apps can read a notification, so the title's id is hashed with the account's,
     * which is random and known only here.
     */
    private fun titleKey(owner: DownloadEnqueuer.CancelScope, download: DownloadSidecar): String =
        UUID.nameUUIDFromBytes("${owner.accountId}|${download.record.titleId}".toByteArray()).toString()

    private fun Context.entryOf(key: String, download: DownloadSidecar, failure: DownloadFailure?): Entry {
        val name = nameOf(download)
        val body = when {
            failure != null -> getString(R.string.downloads_notification_failed, name, getString(failure.message))
            download.isVideo() -> getString(R.string.downloads_notification_completed, name)
            else -> name
        }
        return Entry(key, name, body)
    }

    /** "Show (S1E2)" for an episode, its date and teams for a game, the title for anything else. */
    private fun Context.nameOf(download: DownloadSidecar): String {
        val series = download.seriesTitle ?: return download.title
        val season = download.seasonNumber ?: return series
        val episode = download.episodeNumber ?: return series
        val saved = download.subtitle
        if (saved != null && EpisodeLabel.englishText(season, episode, null, null, EpisodeCodeStyle.Plain) !in saved) return saved
        return getString(R.string.downloads_notification_episodeName, series, LocaleFormat.codeNumber(season), LocaleFormat.codeNumber(episode))
    }

    private fun DownloadSidecar.isVideo() =
        mediaType == DownloadMediaType.Movie.wire || mediaType == DownloadMediaType.TvShow.wire

    private fun builder(icon: Int, title: String, body: String): NotificationCompat.Builder {
        createChannel(context)
        val open = PendingIntent.getActivity(
            context, 0,
            Intent(Intent.ACTION_VIEW, Uri.parse("silo://downloads")).setPackage(context.packageName)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(icon)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setContentIntent(open)
    }

    @SuppressLint("MissingPermission") // Every caller asks areNotificationsEnabled().
    private fun post(id: Int, notification: Notification) {
        runCatching { manager.notify(CHANNEL_ID, id, notification) }
    }

    companion object {
        private const val CHANNEL_ID = "silo_download_results"
        private const val NEW_EPISODES_ID = 1
        private const val EXTRA_KEYS = "silo.download.keys"
        private const val EXTRA_NAMES = "silo.download.names"
        private const val EXTRA_BODIES = "silo.download.bodies"
        private const val MAX_LINES = 6
        private const val LISTED_AFTER_MS = 1_500L

        /**
         * Its own channel: the progress one is silent, and an app can't raise a channel's
         * importance later. Created again on every post, so its name follows the app language.
         */
        fun createChannel(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val text = AppLocales.wrap(context)
            val channel = NotificationChannel(
                CHANNEL_ID, text.getString(R.string.downloads_notification_resultsChannelName), NotificationManager.IMPORTANCE_DEFAULT,
            ).apply { description = text.getString(R.string.downloads_notification_resultsChannelDescription) }
            context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }
    }
}
