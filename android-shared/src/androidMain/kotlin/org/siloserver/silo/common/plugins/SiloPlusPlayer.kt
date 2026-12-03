package org.siloserver.silo.common.plugins

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast

/**
 * Silo+: which player Emby, Jellyfin and Plex titles play in.
 *
 * - Emby / Plex player: the server converts the audio to AAC while the video
 *   is copied untouched, the same thing the Emby and Plex apps do when a
 *   device can't handle a format. This fixes E-AC3 (Dolby Digital Plus),
 *   TrueHD and DTS problems on Fire TV. Default on Fire TV.
 * - Silo+ player: the original file, every track, bitstream per the Audio settings.
 * - Another app: hands the stream to an installed player (VLC, Kodi, MX Player, Just Player…).
 *
 * The Emby and Plex apps themselves can't be handed a stream by another app;
 * they only play from inside their own app.
 */
object SiloPlusPlayer {
    const val AUTO = "auto"
    const val SERVER = "server"
    const val SILO = "silo"
    const val EXTERNAL = "external"
    private const val PREFS = "silo_plus_audio"
    private const val KEY = "player"

    fun setting(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, AUTO) ?: AUTO

    fun set(context: Context, v: String) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, v).apply()

    /** The player actually used: Auto means the Emby / Plex player on Fire TV, Silo+ elsewhere. */
    fun mode(context: Context): String = when (val v = setting(context)) {
        AUTO -> if (SiloPlusAudio.isFireTv) SERVER else SILO
        else -> v
    }

    fun label(v: String, context: Context? = null): String = when (v) {
        SERVER -> "Emby / Plex player (server converts audio)"
        SILO -> "Silo+ player (original file)"
        EXTERNAL -> "Another app (VLC, Kodi, MX Player…)"
        else -> "Auto" + (context?.let { " – " + label(mode(it)).substringBefore(" (") } ?: "")
    }

    fun showChooser(activity: Activity, onChanged: () -> Unit = {}) {
        val opts = listOf(AUTO, SERVER, SILO, EXTERNAL)
        AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Play Emby, Jellyfin and Plex with")
            .setSingleChoiceItems(opts.map { label(it, activity) }.toTypedArray(), opts.indexOf(setting(activity)).coerceAtLeast(0)) { d, w ->
                set(activity, opts[w])
                d.dismiss()
                onChanged()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Opens [url] in another installed video player. False when there's none. */
    fun openExternal(activity: Activity, url: String, title: String, startMs: Long = 0): Boolean {
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(Uri.parse(url), "video/*")
            .putExtra("title", title)
            .putExtra(Intent.EXTRA_TITLE, title)
            .apply { if (startMs > 0) putExtra("position", startMs) }
        return try {
            activity.startActivity(Intent.createChooser(intent, "Play with"))
            true
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(activity, "No other video player installed. Install VLC, Kodi or MX Player.", Toast.LENGTH_LONG).show()
            false
        }
    }
}
