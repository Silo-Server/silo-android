package org.siloserver.silo.common.plus.shares

import android.content.Context
import org.json.JSONObject

/**
 * Resume points and watched marks for videos on network shares, kept on this
 * device (a share has no server to remember them). The Silo+ player reports
 * here through the "share" report spec.
 */
object ShareResume {

    private const val PREFS = "silo_plus_share_resume"

    fun key(locationId: String, path: String) = "$locationId|$path"

    /** The report spec the player gets for a share video. */
    fun spec(locationId: String, path: String): JSONObject = JSONObject().put("kind", KIND).put("key", key(locationId, path))

    const val KIND = "share"

    private fun read(c: Context, key: String): JSONObject? =
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(key, null)?.let { runCatching { JSONObject(it) }.getOrNull() }

    private fun write(c: Context, key: String, o: JSONObject) =
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(key, o.toString()).apply()

    /** Where to resume, or 0 (finished, never started, or under a minute in). */
    fun position(c: Context, key: String): Long {
        val o = read(c, key) ?: return 0L
        if (o.optBoolean("watched")) return 0L
        val pos = o.optLong("pos")
        return if (pos >= 60_000) pos else 0L
    }

    fun watched(c: Context, key: String): Boolean = read(c, key)?.optBoolean("watched") == true

    /** How far through, 0..1, or null when not started or finished. */
    fun progress(c: Context, key: String): Float? {
        val o = read(c, key) ?: return null
        if (o.optBoolean("watched")) return null
        val pos = o.optLong("pos")
        val dur = o.optLong("dur")
        return if (pos >= 60_000 && dur > 0) (pos.toFloat() / dur).coerceIn(0f, 1f) else null
    }

    fun setWatched(c: Context, key: String, watched: Boolean) {
        val o = read(c, key) ?: JSONObject()
        o.put("watched", watched).put("pos", 0L).put("at", System.currentTimeMillis())
        write(c, key, o)
    }

    /** From the player: [positionMs] now; past 90% (or the end) marks it watched. */
    fun report(c: Context, spec: JSONObject, positionMs: Long) {
        val key = spec.optString("key").ifBlank { return }
        val dur = spec.optLong("duration")
        val o = read(c, key) ?: JSONObject()
        if (dur > 0) o.put("dur", dur)
        val d = o.optLong("dur")
        if (d > 0 && positionMs >= d * 0.9) {
            o.put("watched", true).put("pos", 0L)
        } else if (positionMs > 0) {
            o.put("watched", false).put("pos", positionMs)
        }
        o.put("at", System.currentTimeMillis())
        write(c, key, o)
    }
}
