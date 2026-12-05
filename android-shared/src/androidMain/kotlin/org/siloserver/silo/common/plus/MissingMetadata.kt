package org.siloserver.silo.common.plus

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.text.InputType
import android.view.Gravity
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.content.TextContent
import io.ktor.http.isSuccess
import java.net.URLEncoder
import java.text.Normalizer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.koin.java.KoinJavaComponent

/**
 * Silo+ "Missing metadata": reads a title's name (as the scanner parsed it
 * from the folder and file names, else the title shown), asks the server's
 * metadata providers (TMDB, TheTVDB, IMDb and any metadata plugins) for
 * matches, and applies the best one. A clear match is applied straight away;
 * otherwise the admin picks from the list or searches another name.
 *
 * Uses the server's admin matching API, so only accounts that can curate
 * metadata (admins) see the button.
 */
object MissingMetadata {

    private val client: HttpClient by lazy { KoinJavaComponent.get<HttpClient>(HttpClient::class.java) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    @Volatile private var allowed: Boolean? = null

    /** Whether the signed-in account may fix metadata. Cached after the first check. */
    suspend fun canUse(): Boolean {
        allowed?.let { return it }
        val ok = runCatching {
            val res = client.get("/api/v2/account/me")
            if (!res.status.isSuccess()) return@runCatching false
            val me = JSONObject(res.bodyAsText())
            val perms = me.optJSONArray("permissions") ?: JSONArray()
            me.optString("role") == "admin" ||
                (0 until perms.length()).any { perms.optString(it) == "metadata_curation" }
        }.getOrDefault(false)
        allowed = ok
        return ok
    }

    /** Forgets the cached answer (after switching account). */
    fun reset() {
        allowed = null
    }

    private class Candidate(val title: String, val year: Int, val ids: JSONObject, val sources: List<String>, val score: Double, val type: String)

    /**
     * Runs the scan for [contentId]. [onDone] runs after a match is applied,
     * so the page can reload.
     */
    fun run(activity: Activity, contentId: String, title: String, year: Int, onDone: () -> Unit) {
        val status = TextView(activity).apply { textSize = 15f; text = "Reading the name…" }
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val p = dp(activity, 22)
            setPadding(p, p, p, p)
            addView(ProgressBar(activity), LinearLayout.LayoutParams(dp(activity, 36), dp(activity, 36)))
            addView(status, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(activity, 16) })
        }
        val progress = AlertDialog.Builder(activity).setTitle("Missing metadata").setView(box).setCancelable(true).show()
        scope.launch {
            try {
                // 1. The name the scanner read from the folder and file names.
                val hints = runCatching { getJson("/api/v2/admin/items/${enc(contentId)}/match/hints") }.getOrNull()
                val name = hints?.optString("title").orEmpty().ifBlank { title }
                val y = hints?.optInt("year")?.takeIf { it > 0 } ?: year
                val ids = hints?.optJSONObject("provider_ids") ?: JSONObject()
                search(activity, progress, status, contentId, name, y, ids, onDone)
            } catch (e: Exception) {
                fail(activity, progress, e)
            }
        }
    }

    private suspend fun search(
        activity: Activity,
        progress: AlertDialog,
        status: TextView,
        contentId: String,
        name: String,
        year: Int,
        ids: JSONObject,
        onDone: () -> Unit,
    ) {
        status.text = "Searching TMDB, TheTVDB and IMDb for “$name”${if (year > 0) " ($year)" else ""}…"
        var found = find(contentId, name, year, ids)
        if (found.isEmpty() && year > 0) found = find(contentId, name, 0, JSONObject())
        if (activity.isFinishing || !progress.isShowing) return
        val best = confident(found, name, year)
        if (best != null) {
            apply(activity, progress, status, contentId, best, onDone)
            return
        }
        progress.dismiss()
        choose(activity, contentId, name, year, found, onDone)
    }

    private suspend fun find(contentId: String, name: String, year: Int, ids: JSONObject): List<Candidate> {
        val body = JSONObject().put("title", name).put("limit", 15)
        if (year > 0) body.put("year", year)
        ids.optString("imdb").takeIf { it.isNotBlank() }?.let { body.put("imdb_id", it) }
        ids.optString("tmdb").takeIf { it.isNotBlank() }?.let { body.put("tmdb_id", it) }
        ids.optString("tvdb").takeIf { it.isNotBlank() }?.let { body.put("tvdb_id", it) }
        val res = postJson("/api/v2/admin/items/${enc(contentId)}/match/search", body)
        val arr = res.optJSONArray("candidates") ?: JSONArray()
        return (0 until arr.length()).mapNotNull { i ->
            val c = arr.optJSONObject(i) ?: return@mapNotNull null
            val pids = c.optJSONObject("provider_ids") ?: JSONObject()
            if (pids.length() == 0) return@mapNotNull null
            val src = c.optJSONArray("sources")?.let { s -> (0 until s.length()).map { s.optString(it) } }.orEmpty()
            Candidate(c.optString("title"), c.optInt("year"), pids, src, c.optDouble("match_score", 0.0), c.optString("content_type"))
        }
    }

    /** A candidate safe to apply without asking: same name, same (or next) year, and no equally good rival. */
    private fun confident(found: List<Candidate>, name: String, year: Int): Candidate? {
        val key = norm(name)
        val strong = found.filter { c ->
            norm(c.title) == key && (year <= 0 || c.year <= 0 || kotlin.math.abs(c.year - year) <= 1)
        }
        if (strong.isEmpty()) return null
        val top = strong.first()
        // Two different titles with the same name and year: ask.
        return if (strong.size == 1 || year > 0 && strong.count { it.year == top.year } == 1) top else null
    }

    private suspend fun apply(activity: Activity, progress: AlertDialog, status: TextView, contentId: String, c: Candidate, onDone: () -> Unit) {
        status.text = "Found “${c.title}”${if (c.year > 0) " (${c.year})" else ""}. Getting its metadata…"
        try {
            postJson("/api/v2/admin/items/${enc(contentId)}/match/apply", JSONObject().put("provider_ids", c.ids))
            // Artwork, cast and the rest follow from a refresh.
            runCatching { postJson("/api/v2/admin/items/${enc(contentId)}/refresh-metadata", JSONObject().put("mode", "quick")) }
            if (progress.isShowing) progress.dismiss()
            Toast.makeText(activity, "Metadata updated: ${c.title}${if (c.year > 0) " (${c.year})" else ""} from ${sourceLabel(c)}", Toast.LENGTH_LONG).show()
            onDone()
        } catch (e: Exception) {
            fail(activity, progress, e)
        }
    }

    private fun choose(activity: Activity, contentId: String, name: String, year: Int, found: List<Candidate>, onDone: () -> Unit) {
        if (activity.isFinishing) return
        val b = AlertDialog.Builder(activity)
            .setTitle(if (found.isEmpty()) "Nothing found for “$name”" else "Which one is it?")
            .setNeutralButton("Search another name") { _, _ -> askName(activity, contentId, name, year, onDone) }
            .setNegativeButton("Cancel", null)
        if (found.isEmpty()) {
            b.setMessage("TMDB, TheTVDB and IMDb had nothing under that name. Try the title as it's officially known, or add the year.")
        } else {
            val labels = found.map { c ->
                buildString {
                    append(c.title)
                    if (c.year > 0) append(" (").append(c.year).append(')')
                    if (c.type.isNotBlank()) append(" · ").append(c.type)
                    append(" · ").append(sourceLabel(c))
                }
            }.toTypedArray()
            b.setItems(labels) { _, i ->
                val status = TextView(activity).apply { textSize = 15f }
                val box = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    val p = dp(activity, 22)
                    setPadding(p, p, p, p)
                    addView(ProgressBar(activity), LinearLayout.LayoutParams(dp(activity, 36), dp(activity, 36)))
                    addView(status, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(activity, 16) })
                }
                val progress = AlertDialog.Builder(activity).setTitle("Missing metadata").setView(box).show()
                scope.launch { apply(activity, progress, status, contentId, found[i], onDone) }
            }
        }
        b.show()
    }

    private fun askName(activity: Activity, contentId: String, name: String, year: Int, onDone: () -> Unit) {
        val input = EditText(activity).apply {
            setText(if (year > 0) "$name $year" else name)
            inputType = InputType.TYPE_CLASS_TEXT
            setSelection(text.length)
        }
        val wrap = LinearLayout(activity).apply {
            val p = dp(activity, 20)
            setPadding(p, dp(activity, 8), p, 0)
            addView(input, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        AlertDialog.Builder(activity)
            .setTitle("Search for")
            .setMessage("The title, optionally with its year, e.g. The Office 2005")
            .setView(wrap)
            .setPositiveButton("Search") { _, _ ->
                val text = input.text.toString().trim()
                if (text.isEmpty()) return@setPositiveButton
                // A trailing year narrows the search.
                val m = Regex("^(.*?)[\\s(]+((?:19|20)\\d\\d)\\)?$").find(text)
                val newName = m?.groupValues?.get(1)?.trim()?.ifBlank { null } ?: text
                val newYear = m?.groupValues?.get(2)?.toIntOrNull() ?: 0
                val status = TextView(activity).apply { textSize = 15f }
                val box = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    val p = dp(activity, 22)
                    setPadding(p, p, p, p)
                    addView(ProgressBar(activity), LinearLayout.LayoutParams(dp(activity, 36), dp(activity, 36)))
                    addView(status, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(activity, 16) })
                }
                val progress = AlertDialog.Builder(activity).setTitle("Missing metadata").setView(box).show()
                scope.launch {
                    try {
                        search(activity, progress, status, contentId, newName, newYear, JSONObject(), onDone)
                    } catch (e: Exception) {
                        fail(activity, progress, e)
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun fail(activity: Activity, progress: AlertDialog, e: Exception) {
        if (progress.isShowing) progress.dismiss()
        if (activity.isFinishing) return
        AlertDialog.Builder(activity)
            .setTitle("Couldn't fix the metadata")
            .setMessage(e.message ?: "Something went wrong.")
            .setPositiveButton("OK", null)
            .show()
    }

    private fun sourceLabel(c: Candidate): String {
        val names = (c.sources.ifEmpty { c.ids.keys().asSequence().toList() }).map {
            when (it.lowercase()) {
                "tmdb" -> "TMDB"
                "tvdb" -> "TheTVDB"
                "imdb" -> "IMDb"
                else -> it
            }
        }.distinct()
        return names.joinToString(", ").ifBlank { "your metadata providers" }
    }

    private suspend fun getJson(path: String): JSONObject {
        val res = client.get(path)
        val text = res.bodyAsText()
        if (!res.status.isSuccess()) throw IllegalStateException(problem(text, res.status.value))
        return runCatching { JSONObject(text) }.getOrElse { JSONObject() }
    }

    private suspend fun postJson(path: String, body: JSONObject): JSONObject {
        val res = client.post(path) { setBody(TextContent(body.toString(), ContentType.Application.Json)) }
        val text = res.bodyAsText()
        if (!res.status.isSuccess()) throw IllegalStateException(problem(text, res.status.value))
        return runCatching { JSONObject(text) }.getOrElse { JSONObject() }
    }

    private fun problem(text: String, code: Int): String {
        val j = runCatching { JSONObject(text) }.getOrNull()
        val msg = j?.optString("detail").orEmpty().ifBlank { j?.optString("title").orEmpty() }
        return when {
            code == 403 -> "Only Silo admins can fix metadata."
            msg.isNotBlank() -> msg
            else -> "The server answered HTTP $code."
        }
    }

    private fun norm(s: String): String =
        Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD)
            .replace(Regex("\\p{M}+"), "")
            .replace("&", "and")
            .replace(Regex("^(the|a|an)\\s+"), "")
            .replace(Regex("[^a-z0-9]+"), "")

    private fun enc(id: String) = URLEncoder.encode(id, "UTF-8").replace("+", "%20").replace("%3A", ":")

    private fun dp(c: Context, v: Int) = (v * c.resources.displayMetrics.density).toInt()
}
