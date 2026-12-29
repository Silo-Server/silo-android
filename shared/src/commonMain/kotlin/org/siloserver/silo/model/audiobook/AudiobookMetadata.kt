package org.siloserver.silo.model.audiobook

import org.siloserver.silo.model.ebook.MediaPerson
import org.siloserver.silo.model.ebook.MediaRelatedContent
import org.siloserver.silo.model.ebook.MediaSeriesGroup
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class AudiobookMetadata(
    val authors: List<MediaPerson> = emptyList(),
    val narrators: List<MediaPerson> = emptyList(),
    val publisher: String? = null,
    @SerialName("total_duration_seconds") val totalDurationSeconds: Int? = null,
    val series: MediaSeriesGroup? = null,
    val related: MediaRelatedContent = MediaRelatedContent(),
) {
    val authorNames: String?
        get() = authors.mapNotNull { it.name.takeIf(String::isNotBlank) }
            .joinToString(", ")
            .takeIf(String::isNotBlank)

    val narratorNames: String?
        get() = narrators.mapNotNull { it.name.takeIf(String::isNotBlank) }
            .joinToString(", ")
            .takeIf(String::isNotBlank)
}
