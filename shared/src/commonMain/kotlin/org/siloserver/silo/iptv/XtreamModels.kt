package org.siloserver.silo.iptv

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.util.Base64

/**
 * Lossy decoders for Xtream Codes JSON payloads.
 *
 * Real Xtream panels frequently disagree on JSON types (returning `"12"`, `12`,
 * `12.0`, `true`, or `null` for the exact same field). Decoding through
 * [JsonElement] keeps only the fields Live TV uses and skips malformed entries
 * instead of failing an entire 20,000-channel lineup.
 */
object XtreamJsonParser {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    data class AccountInfo(
        val auth: Int?,
        val status: String?,
        val expiresAtEpochMs: Long?,
        val isTrial: Boolean,
        val activeConnections: Int?,
        val maxConnections: Int?,
        val serverTimeZone: String?,
        val serverTimestampMs: Long?,
    ) {
        val isAuthenticated: Boolean
            get() = auth != 0 && (status == null || status.equals("active", ignoreCase = true))
    }

    data class RawCategory(
        val id: String,
        val name: String,
    )

    data class RawStream(
        val streamId: Int,
        val number: Int,
        val name: String,
        val iconUrl: String?,
        val epgChannelId: String?,
        val categoryId: String?,
        val hasArchive: Boolean,
        val archiveDays: Int,
        val isAdult: Boolean,
    )

    data class RawEpgListing(
        val title: String,
        val description: String?,
        val startUtcMs: Long,
        val endUtcMs: Long,
        val hasArchive: Boolean,
    )

    fun parseAccountInfo(body: String): AccountInfo {
        val root = json.parseToJsonElement(body) as? JsonObject
            ?: throw IllegalArgumentException("Expected JSON object from player_api.php")
        val user = root["user_info"] as? JsonObject
            ?: throw IllegalArgumentException("Missing user_info in player_api.php response")
        val server = root["server_info"] as? JsonObject

        val expSeconds = user.lossyLong("exp_date")?.takeIf { it > 0L }
        val tsSeconds = server?.lossyLong("timestamp_now")?.takeIf { it > 0L }

        return AccountInfo(
            auth = user.lossyInt("auth"),
            status = user.lossyString("status"),
            expiresAtEpochMs = expSeconds?.times(1000L),
            isTrial = (user.lossyInt("is_trial") ?: 0) != 0,
            activeConnections = user.lossyInt("active_cons"),
            maxConnections = user.lossyInt("max_connections"),
            serverTimeZone = server?.lossyString("timezone")?.takeIf { it.isNotBlank() },
            serverTimestampMs = tsSeconds?.times(1000L),
        )
    }

    fun parseLiveCategories(body: String): List<RawCategory> {
        val array = json.parseToJsonElement(body) as? JsonArray ?: return emptyList()
        return buildList(array.size) {
            for (el in array) {
                val obj = el as? JsonObject ?: continue
                val id = obj.lossyString("category_id")?.takeIf { it.isNotBlank() } ?: continue
                val name = obj.lossyString("category_name")?.trim().orEmpty()
                add(RawCategory(id = id, name = name.ifEmpty { "Category $id" }))
            }
        }
    }

    fun parseLiveStreams(body: String): List<RawStream> {
        val array = json.parseToJsonElement(body) as? JsonArray ?: return emptyList()
        return buildList(array.size) {
            for ((idx, el) in array.withIndex()) {
                val obj = el as? JsonObject ?: continue
                val streamId = obj.lossyInt("stream_id") ?: continue
                val number = obj.lossyInt("num") ?: (idx + 1)
                val name = obj.lossyString("name")?.trim().orEmpty()
                if (name.isEmpty()) continue
                add(
                    RawStream(
                        streamId = streamId,
                        number = number,
                        name = name,
                        iconUrl = obj.lossyString("stream_icon")?.trim()?.takeIf { it.isNotEmpty() },
                        epgChannelId = obj.lossyString("epg_channel_id")?.trim()?.takeIf { it.isNotEmpty() },
                        categoryId = obj.lossyString("category_id")?.trim()?.takeIf { it.isNotEmpty() },
                        hasArchive = (obj.lossyInt("tv_archive") ?: 0) == 1,
                        archiveDays = (obj.lossyInt("tv_archive_duration") ?: 0).coerceAtLeast(0),
                        isAdult = (obj.lossyInt("is_adult") ?: 0) == 1,
                    ),
                )
            }
        }
    }

    fun parseEpgListings(body: String): List<RawEpgListing> {
        val root = json.parseToJsonElement(body) as? JsonObject ?: return emptyList()
        val array = root["epg_listings"] as? JsonArray ?: return emptyList()
        return buildList(array.size) {
            for (el in array) {
                val obj = el as? JsonObject ?: continue
                val rawTitle = obj.lossyString("title") ?: continue
                val title = decodeMaybeBase64(rawTitle).trim()
                if (title.isEmpty()) continue
                val rawDesc = obj.lossyString("description")
                val desc = rawDesc?.let { decodeMaybeBase64(it).trim() }?.takeIf { it.isNotEmpty() }
                val startSec = obj.lossyLong("start_timestamp") ?: continue
                val endSec = obj.lossyLong("stop_timestamp") ?: continue
                if (endSec <= startSec) continue
                val hasArchive = (obj.lossyInt("has_archive") ?: 0) == 1
                add(
                    RawEpgListing(
                        title = title,
                        description = desc,
                        startUtcMs = startSec * 1000L,
                        endUtcMs = endSec * 1000L,
                        hasArchive = hasArchive,
                    ),
                )
            }
        }
    }

    internal fun decodeMaybeBase64(value: String): String {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) return ""
        return runCatching {
            val decoded = Base64.getDecoder().decode(trimmed)
            val text = String(decoded, Charsets.UTF_8)
            // Guard against valid base64 coincidences on plain ASCII words containing control chars.
            if (text.any { it.code < 0x20 && it != '\n' && it != '\r' && it != '\t' }) trimmed else text
        }.getOrDefault(trimmed)
    }

    private fun JsonObject.lossyString(key: String): String? {
        val el: JsonElement = this[key] ?: return null
        if (el is JsonNull) return null
        val prim = el as? JsonPrimitive ?: return null
        return prim.contentOrNull
    }

    private fun JsonObject.lossyInt(key: String): Int? =
        lossyLong(key)?.toInt()

    private fun JsonObject.lossyLong(key: String): Long? {
        val raw = lossyString(key)?.trim() ?: return null
        if (raw.isEmpty()) return null
        if (raw.equals("true", ignoreCase = true)) return 1L
        if (raw.equals("false", ignoreCase = true)) return 0L
        raw.toLongOrNull()?.let { return it }
        return raw.toDoubleOrNull()?.takeIf { it.isFinite() }?.toLong()
    }
}
