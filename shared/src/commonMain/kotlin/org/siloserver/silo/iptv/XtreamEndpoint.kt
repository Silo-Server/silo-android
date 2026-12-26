package org.siloserver.silo.iptv

import java.net.URI
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Validated Xtream Codes server & login. Passwords are stored separately in
 * encrypted preferences and only combined in memory when building requests.
 */
@ConsistentCopyVisibility
data class XtreamCredentials private constructor(
    /** Normalized `scheme://host[:port]` with no trailing slash, path, query, or fragment. */
    val serverOrigin: String,
    val username: String,
    val password: String,
) {
    companion object {
        fun parse(server: String, username: String, password: String): XtreamCredentials? {
            val trimmed = server.trim()
            val u = username.trim()
            val p = password
            if (trimmed.isEmpty() || u.isEmpty() || p.isEmpty()) return null
            val withScheme = if ("://" in trimmed) trimmed else "http://$trimmed"
            val uri = runCatching { URI(withScheme) }.getOrNull() ?: return null
            val scheme = uri.scheme?.lowercase() ?: return null
            if (scheme != "http" && scheme != "https") return null
            val host = uri.host?.takeIf { it.isNotBlank() } ?: return null
            val portPart = if (uri.port in 1..65535) ":${uri.port}" else ""
            return XtreamCredentials(
                serverOrigin = "$scheme://$host$portPart",
                username = u,
                password = p,
            )
        }
    }
}

/**
 * Closed set of every request Silo Live TV may ever send to an Xtream Codes
 * provider. Mirrors `silo-apple`'s `XtreamEndpoint` contract:
 *
 * **Live TV & Catch-up only** — there is intentionally no variant that can
 * express `get_vod_*`, `get_series*`, `/movie/`, or `/series/`.
 */
sealed class XtreamEndpoint {
    /** `player_api.php` without action: returns `user_info` and `server_info`. */
    data object AccountInfo : XtreamEndpoint()

    /** `player_api.php?...&action=get_live_categories` */
    data object LiveCategories : XtreamEndpoint()

    /** `player_api.php?...&action=get_live_streams[&category_id=...]` */
    data class LiveStreams(val categoryId: String? = null) : XtreamEndpoint()

    /** Per-channel short EPG fallback when XMLTV listings are missing. */
    data class ShortEpg(val streamId: Int, val limit: Int? = null) : XtreamEndpoint()

    /** Per-channel listings including catch-up archive entries. */
    data class SimpleDataTable(val streamId: Int) : XtreamEndpoint()

    /** Full XMLTV guide (`xmltv.php`). */
    data object Xmltv : XtreamEndpoint()

    /** Live channel stream URL (`/live/{user}/{pass}/{streamId}.{ts|m3u8}`). */
    data class LiveStream(
        val streamId: Int,
        val format: IptvStreamFormat = IptvStreamFormat.MPEG_TS,
    ) : XtreamEndpoint()

    /** Catch-up / timeshift recording (`/timeshift/{user}/{pass}/{dur}/{YYYY-MM-DD:HH-MM}/{streamId}.{ext}`). */
    data class Timeshift(
        val streamId: Int,
        val startUtcMs: Long,
        val durationMinutes: Int,
        val serverTimeZoneId: String? = null,
        val format: IptvStreamFormat = IptvStreamFormat.MPEG_TS,
    ) : XtreamEndpoint()

    /** Safe endpoint label for logs and the 24h request counter (never contains credentials). */
    val logName: String
        get() = when (this) {
            AccountInfo -> "player_api"
            LiveCategories -> "get_live_categories"
            is LiveStreams -> if (categoryId == null) "get_live_streams" else "get_live_streams(category)"
            is ShortEpg -> "get_short_epg"
            is SimpleDataTable -> "get_simple_data_table"
            Xmltv -> "xmltv.php"
            is LiveStream -> "live.${format.extension}"
            is Timeshift -> "timeshift.${format.extension}"
        }

    val isStream: Boolean
        get() = this is LiveStream || this is Timeshift

    fun buildUrl(credentials: XtreamCredentials): String {
        val base = credentials.serverOrigin
        val qUser = encodeQuery(credentials.username)
        val qPass = encodeQuery(credentials.password)
        val pUser = encodePathSegment(credentials.username)
        val pPass = encodePathSegment(credentials.password)

        return when (this) {
            AccountInfo -> "$base/player_api.php?username=$qUser&password=$qPass"
            LiveCategories -> "$base/player_api.php?username=$qUser&password=$qPass&action=get_live_categories"
            is LiveStreams -> buildString {
                append("$base/player_api.php?username=$qUser&password=$qPass&action=get_live_streams")
                if (!categoryId.isNullOrBlank()) {
                    append("&category_id=").append(encodeQuery(categoryId))
                }
            }
            is ShortEpg -> buildString {
                append("$base/player_api.php?username=$qUser&password=$qPass&action=get_short_epg&stream_id=$streamId")
                if (limit != null && limit > 0) {
                    append("&limit=$limit")
                }
            }
            is SimpleDataTable ->
                "$base/player_api.php?username=$qUser&password=$qPass&action=get_simple_data_table&stream_id=$streamId"
            Xmltv -> "$base/xmltv.php?username=$qUser&password=$qPass"
            is LiveStream -> "$base/live/$pUser/$pPass/$streamId.${format.extension}"
            is Timeshift -> {
                val dur = durationMinutes.coerceAtLeast(1)
                val stamp = formatTimeshiftStamp(startUtcMs, serverTimeZoneId)
                "$base/timeshift/$pUser/$pPass/$dur/$stamp/$streamId.${format.extension}"
            }
        }
    }

    companion object {
        val allowedActions: Set<String> = setOf(
            "get_live_categories",
            "get_live_streams",
            "get_short_epg",
            "get_simple_data_table",
        )

        fun formatTimeshiftStamp(startUtcMs: Long, serverTimeZoneId: String?): String {
            val tz = serverTimeZoneId
                ?.takeIf { it.isNotBlank() }
                ?.let { TimeZone.getTimeZone(it) }
                ?: TimeZone.getTimeZone("UTC")
            val fmt = SimpleDateFormat("yyyy-MM-dd:HH-mm", Locale.US).apply {
                timeZone = tz
            }
            return fmt.format(Date(startUtcMs))
        }

        private fun encodeQuery(value: String): String =
            URLEncoder.encode(value, "UTF-8").replace("+", "%20")

        private fun encodePathSegment(value: String): String =
            URLEncoder.encode(value, "UTF-8").replace("+", "%20")
    }
}
