package org.siloserver.silo.model.download

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * What a downloaded movie's page shows that its saved row doesn't hold, from
 * `GET /api/v2/downloads/{id}/manifest`. Saved as [OFFLINE_TITLE_FILE] beside
 * the download's artwork. Downloads made before this existed have none.
 */
@Serializable
data class OfflineTitleInfo(
    @SerialName("content_rating") val contentRating: String? = null,
    val genres: List<String> = emptyList(),
    @SerialName("backdrop_thumbhash") val backdropThumbhash: String? = null,
    @SerialName("codec_video") val codecVideo: String? = null,
    @SerialName("codec_audio") val codecAudio: String? = null,
    val resolution: String? = null,
    val hdr: Boolean = false,
    /** `original`, `remux` or `transcode`. */
    @SerialName("delivery_format") val deliveryFormat: String? = null,
)

const val OFFLINE_TITLE_FILE = "title.json"

/** Decodes the manifest's title subset, or a saved [OfflineTitleInfo]; null for a body that is not an object. */
fun decodeOfflineTitleInfo(body: String): OfflineTitleInfo? =
    runCatching { offlineManifestJson.decodeFromString(OfflineTitleInfo.serializer(), body) }.getOrNull()

fun OfflineTitleInfo.encode(): String = offlineManifestJson.encodeToString(OfflineTitleInfo.serializer(), this)
