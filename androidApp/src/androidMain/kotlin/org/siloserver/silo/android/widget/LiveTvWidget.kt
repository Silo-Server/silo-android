package org.siloserver.silo.android.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.view.View
import android.widget.RemoteViews
import org.siloserver.silo.android.R
import org.siloserver.silo.common.plugins.LiveTvPlayerActivity
import org.siloserver.silo.common.plugins.LiveTvRecents
import java.io.File

/**
 * Silo+ home-screen widget (phone): the four channels watched most
 * recently, one tap from playing, plus a shortcut into the TV guide.
 */
class LiveTvWidget : AppWidgetProvider() {

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        ids.forEach { manager.updateAppWidget(it, build(context)) }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action == LiveTvRecents.ACTION_CHANGED) refresh(context)
    }

    companion object {
        private val TILES = intArrayOf(R.id.tile0, R.id.tile1, R.id.tile2, R.id.tile3)
        private val IMAGES = intArrayOf(R.id.img0, R.id.img1, R.id.img2, R.id.img3)
        private val NAMES = intArrayOf(R.id.name0, R.id.name1, R.id.name2, R.id.name3)

        /** Redraws every placed widget. */
        fun refresh(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(ComponentName(context, LiveTvWidget::class.java))
            if (ids.isEmpty()) return
            val views = build(context)
            ids.forEach { manager.updateAppWidget(it, views) }
        }

        private fun build(context: Context): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.silo_plus_live_widget)
            val recent = LiveTvRecents.recent(context).take(TILES.size)
            views.setViewVisibility(R.id.widget_empty, if (recent.isEmpty()) View.VISIBLE else View.GONE)
            views.setViewVisibility(R.id.widget_tiles, if (recent.isEmpty()) View.GONE else View.VISIBLE)

            // "Guide ›": the newest channel, with the guide open. Without one, open Silo+.
            val guideIntent = recent.firstOrNull()?.let { r ->
                LiveTvRecents.specFor(context, r.id, true)?.let { LiveTvPlayerActivity.intent(context, it) }
            } ?: context.packageManager.getLaunchIntentForPackage(context.packageName)
            guideIntent?.let { views.setOnClickPendingIntent(R.id.widget_header, pending(context, 100, it)) }

            TILES.indices.forEach { i ->
                val r = recent.getOrNull(i)
                if (r == null) {
                    views.setViewVisibility(TILES[i], View.INVISIBLE)
                    return@forEach
                }
                views.setViewVisibility(TILES[i], View.VISIBLE)
                views.setTextViewText(NAMES[i], if (r.num > 0) "${r.num} ${r.name}" else r.name)
                val bmp = poster(r.poster)
                if (bmp != null) views.setImageViewBitmap(IMAGES[i], bmp) else views.setImageViewResource(IMAGES[i], R.mipmap.ic_launcher)
                LiveTvRecents.specFor(context, r.id, false)?.let { spec ->
                    views.setOnClickPendingIntent(TILES[i], pending(context, 200 + i, LiveTvPlayerActivity.intent(context, spec)))
                }
            }
            return views
        }

        private fun pending(context: Context, code: Int, intent: Intent): PendingIntent =
            PendingIntent.getActivity(context, code, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

        /** The channel's poster card, scaled down: widget bitmaps share a small IPC budget. */
        private fun poster(path: String): Bitmap? {
            val file = File(path.removePrefix("file://"))
            if (path.isBlank() || !file.exists()) return null
            val opts = BitmapFactory.Options().apply { inSampleSize = 3 }
            return runCatching { BitmapFactory.decodeFile(file.absolutePath, opts) }.getOrNull()
        }
    }
}
