package org.siloserver.silo.playback

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import org.siloserver.silo.network.PlaybackRealtimeEvent

/** `chapter_thumbnail_ready`: the server made the picture of one chapter. [chapterIndex] is its own number for it. */
data class PlaybackChapterThumbnail(val fileId: Int, val chapterIndex: Int, val url: String, val thumbhash: String?)

/** Null unless it names a file, a chapter and a picture. */
fun decodeChapterThumbnail(payload: JsonObject): PlaybackChapterThumbnail? {
    fun number(key: String) = (payload[key] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
    fun text(key: String) = (payload[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
    return PlaybackChapterThumbnail(
        fileId = number("file_id") ?: return null,
        chapterIndex = number("chapter_index") ?: return null,
        url = text("thumbnail_url") ?: return null,
        thumbhash = text("thumbnail_thumbhash"),
    )
}

/** For the apps, which don't know the JSON types. */
fun decodeChapterThumbnail(event: PlaybackRealtimeEvent.ServerEvent): PlaybackChapterThumbnail? =
    decodeChapterThumbnail(event.payload)
