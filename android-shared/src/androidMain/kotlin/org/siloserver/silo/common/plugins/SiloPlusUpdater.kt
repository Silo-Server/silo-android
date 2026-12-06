package org.siloserver.silo.common.plugins

import android.app.Activity
import android.app.AlertDialog
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.util.TypedValue
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Silo+ updates itself from its GitHub releases
 * (github.com/Pedrod86/silo-android, tags `plus-vX.Y.Z`).
 *
 * On launch (at most every 6 hours) it checks the latest release; if it is
 * newer than this build it offers to update, downloads the phone or TV APK
 * and hands it to Android's package installer, which asks to confirm.
 * Releases are signed with the same key, so they install over this one.
 */
object SiloPlusUpdater {

    private const val REPO = "Pedrod86/silo-android"
    private const val PREFS = "silo_plus_updates"
    private const val CHECK_EVERY_MS = 6 * 60 * 60 * 1000L
    private const val ACTION_STATUS = "org.siloserver.silo.plugins.UPDATE_STATUS"

    private data class Release(val version: String, val notes: String, val apkUrl: String, val size: Long)

    /** Called from the main activities: checks quietly now and then. */
    fun checkOnLaunch(activity: Activity) {
        val prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (now - prefs.getLong("last_check", 0L) < CHECK_EVERY_MS) return
        prefs.edit().putLong("last_check", now).apply()
        check(activity, quiet = true)
    }

    /** From Settings: always checks and says when it's up to date. */
    fun checkNow(activity: Activity) {
        Toast.makeText(activity, "Checking for Silo+ updates…", Toast.LENGTH_SHORT).show()
        check(activity, quiet = false)
    }

    /** This build's version, e.g. "1.4.0". */
    fun currentVersion(context: Context): String = runCatching {
        @Suppress("DEPRECATION")
        context.packageManager.getPackageInfo(context.packageName, 0).versionName
    }.getOrNull().orEmpty()

    private fun isTv(context: Context): Boolean =
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK) ||
            (context.resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK) == Configuration.UI_MODE_TYPE_TELEVISION

    private fun check(activity: Activity, quiet: Boolean) {
        MainScope().launch {
            val release = runCatching { withContext(Dispatchers.IO) { latest(isTv(activity)) } }.getOrNull()
            if (activity.isFinishing || activity.isDestroyed) return@launch
            val current = currentVersion(activity)
            when {
                release == null -> if (!quiet) Toast.makeText(activity, "Couldn't reach GitHub to check for updates", Toast.LENGTH_LONG).show()
                newer(release.version, current) -> {
                    val skipped = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("skipped", null)
                    if (quiet && skipped == release.version) return@launch
                    offer(activity, release, current)
                }
                else -> if (!quiet) Toast.makeText(activity, "Silo+ is up to date ($current)", Toast.LENGTH_SHORT).show()
            }
        }
    }

    /**
     * The latest release. GitHub's API allows only 60 checks an hour from one
     * home connection (every phone and TV on the Wi-Fi shares it), so when it
     * refuses or can't be reached, the release page's redirect is used instead:
     * it isn't limited, and the APK's link follows from the version.
     */
    private fun latest(tv: Boolean): Release? =
        runCatching { latestFromApi(tv) }.getOrNull()
            ?: runCatching { latestFromWeb(tv) }.getOrNull()
            ?: runCatching { Thread.sleep(1500); latestFromWeb(tv) }.getOrNull()

    /** github.com/…/releases/latest redirects to …/releases/tag/plus-vX.Y.Z. */
    private fun latestFromWeb(tv: Boolean): Release? {
        val conn = URL("https://github.com/$REPO/releases/latest").openConnection() as HttpURLConnection
        val tag = try {
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 10_000
            conn.readTimeout = 15_000
            conn.setRequestProperty("User-Agent", "SiloPlus-Updater")
            if (conn.responseCode !in 300..399) return null
            conn.getHeaderField("Location")?.substringAfterLast("/tag/", "")?.substringBefore('?').orEmpty()
        } finally {
            conn.disconnect()
        }
        if (!tag.startsWith("plus-v")) return null
        val version = tag.removePrefix("plus-v")
        val apk = (if (tv) "silo-plus-tv-" else "silo-plus-phone-") + version + ".apk"
        return Release(version, "", "https://github.com/$REPO/releases/download/$tag/$apk", 0L)
    }

    private fun latestFromApi(tv: Boolean): Release? {
        val conn = URL("https://api.github.com/repos/$REPO/releases/latest").openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 10_000
            conn.readTimeout = 15_000
            conn.setRequestProperty("Accept", "application/vnd.github+json")
            conn.setRequestProperty("User-Agent", "SiloPlus-Updater")
            if (conn.responseCode != 200) return null
            val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            val tag = json.optString("tag_name")
            if (!tag.startsWith("plus-v")) return null
            val version = tag.removePrefix("plus-v")
            val want = if (tv) "silo-plus-tv-" else "silo-plus-phone-"
            val assets = json.optJSONArray("assets") ?: return null
            for (i in 0 until assets.length()) {
                val a = assets.optJSONObject(i) ?: continue
                val name = a.optString("name")
                if (name.startsWith(want) && name.endsWith(".apk")) {
                    return Release(version, json.optString("body").trim(), a.optString("browser_download_url"), a.optLong("size"))
                }
            }
            return null
        } finally {
            conn.disconnect()
        }
    }

    /** True if [a] is a higher version than [b] ("1.10.0" > "1.9.3"). */
    private fun newer(a: String, b: String): Boolean {
        fun parts(v: String) = v.split('.', '-', '+').map { it.toIntOrNull() ?: 0 }
        val x = parts(a)
        val y = parts(b)
        for (i in 0 until maxOf(x.size, y.size)) {
            val p = x.getOrElse(i) { 0 }
            val q = y.getOrElse(i) { 0 }
            if (p != q) return p > q
        }
        return false
    }

    private fun offer(activity: Activity, release: Release, current: String) {
        val notes = release.notes.lineSequence().filter { it.isNotBlank() }.take(8).joinToString("\n").take(600)
        val mb = if (release.size > 0) " (${release.size / (1024 * 1024)} MB)" else ""
        AlertDialog.Builder(activity)
            .setTitle("Silo+ ${release.version} is available")
            .setMessage("You have $current.$mb\n\n$notes")
            .setPositiveButton("Update") { _, _ -> download(activity, release) }
            .setNeutralButton("Skip this version") { _, _ ->
                activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("skipped", release.version).apply()
            }
            .setNegativeButton("Later", null)
            .show()
    }

    private fun download(activity: Activity, release: Release) {
        val pad = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 24f, activity.resources.displayMetrics).toInt()
        val bar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
        val label = TextView(activity).apply { text = "Downloading Silo+ ${release.version}…" }
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad / 2)
            addView(label)
            addView(bar)
        }
        val dialog = AlertDialog.Builder(activity).setView(box).setCancelable(false).show()
        MainScope().launch {
            val file = runCatching {
                withContext(Dispatchers.IO) {
                    fetchApk(activity, release) { pct -> activity.runOnUiThread { bar.progress = pct } }
                }
            }.getOrNull()
            runCatching { dialog.dismiss() }
            if (file == null) {
                Toast.makeText(activity, "The download failed. Try again later.", Toast.LENGTH_LONG).show()
                return@launch
            }
            val ok = runCatching { withContext(Dispatchers.IO) { install(activity, file) } }
            if (ok.isFailure) {
                // Some devices (many TVs) refuse the quiet installer: use the system's install screen.
                if (!openSystemInstaller(activity, file)) {
                    Toast.makeText(activity, "Couldn't start the update: ${ok.exceptionOrNull()?.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun fetchApk(context: Context, release: Release, progress: (Int) -> Unit): File? {
        val dir = File(context.cacheDir, "silo_plus_update").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val out = File(dir, "silo-plus-${release.version}.apk")
        var url = URL(release.apkUrl)
        // GitHub redirects release downloads to its file host.
        repeat(5) {
            val conn = url.openConnection() as HttpURLConnection
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 15_000
            conn.readTimeout = 60_000
            conn.setRequestProperty("User-Agent", "SiloPlus-Updater")
            val code = conn.responseCode
            if (code in 300..399) {
                val next = conn.getHeaderField("Location") ?: return null
                conn.disconnect()
                url = URL(url, next)
                return@repeat
            }
            if (code != 200) {
                conn.disconnect()
                return null
            }
            val total = conn.contentLengthLong.takeIf { it > 0 } ?: release.size
            conn.inputStream.use { input ->
                out.outputStream().use { output ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    var last = -1
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
                        done += n
                        if (total > 0) {
                            val pct = (done * 100 / total).toInt()
                            if (pct != last) {
                                last = pct
                                progress(pct)
                            }
                        }
                    }
                }
            }
            conn.disconnect()
            return out
        }
        return null
    }

    private fun install(context: Context, apk: File) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(context.packageName)
        if (Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        val id = installer.createSession(params)
        installer.openSession(id).use { session ->
            apk.inputStream().use { input ->
                session.openWrite("silo-plus.apk", 0, apk.length()).use { output ->
                    input.copyTo(output, 64 * 1024)
                    session.fsync(output)
                }
            }
            val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT else PendingIntent.FLAG_UPDATE_CURRENT
            val pending = PendingIntent.getBroadcast(
                context,
                id,
                Intent(context, UpdateStatusReceiver::class.java).setAction(ACTION_STATUS),
                flags,
            )
            session.commit(pending.intentSender)
        }
    }

    /**
     * Opens Android's own "install this app" screen for the downloaded APK.
     * Used when the in-app installer fails, which some TVs and phones do
     * (for example "couldn't move" errors while the app is running).
     */
    fun openSystemInstaller(context: Context, apk: File? = null): Boolean {
        val file = apk ?: File(context.cacheDir, "silo_plus_update").listFiles()?.filter { it.name.endsWith(".apk") }?.maxByOrNull { it.lastModified() }
            ?: return false
        return runCatching {
            val uri = androidx.core.content.FileProvider.getUriForFile(context, context.packageName + ".plusupdate", file)
            @Suppress("DEPRECATION")
            val intent = Intent(Intent.ACTION_INSTALL_PACKAGE)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
            context.startActivity(intent)
            true
        }.getOrElse {
            runCatching {
                val uri = androidx.core.content.FileProvider.getUriForFile(context, context.packageName + ".plusupdate", file)
                context.startActivity(
                    Intent(Intent.ACTION_VIEW)
                        .setDataAndType(uri, "application/vnd.android.package-archive")
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK),
                )
                true
            }.getOrDefault(false)
        }
    }

    /** Hears back from the package installer: shows its confirm screen, or why it failed. */
    class UpdateStatusReceiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    @Suppress("DEPRECATION")
                    val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                    confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    runCatching { context.startActivity(confirm) }
                }
                PackageInstaller.STATUS_SUCCESS -> Unit
                PackageInstaller.STATUS_FAILURE_ABORTED -> Unit // cancelled on the confirm screen
                else -> {
                    // Try Android's own install screen with the same file before giving up.
                    if (openSystemInstaller(context)) return
                    val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
                    Toast.makeText(context, "Silo+ update didn't install. $msg".trim(), Toast.LENGTH_LONG).show()
                }
            }
        }
    }
}

/** Its own FileProvider class, so it can sit beside the app's other one. */
class SiloPlusUpdateProvider : androidx.core.content.FileProvider()
