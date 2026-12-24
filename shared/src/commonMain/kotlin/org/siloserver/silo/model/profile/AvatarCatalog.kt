package org.siloserver.silo.model.profile

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class AvatarCatalog(val categories: List<AvatarCategory>)

@Serializable
data class AvatarCategory(val id: String, val label: String, val presets: List<AvatarPreset>)

@Serializable
data class AvatarPreset(
    val id: String,
    val label: String,
    val url: String,
    /** Signed link to the picture. Older servers have only the public [url]. */
    @SerialName("image_url") val imageUrl: String? = null,
)

private val farmId = Regex("farm-[a-z0-9]+(?:-[a-z0-9]+)*")

/** Also works outside the picker, where a profile may refer to a newer preset. */
fun farmAvatarPath(id: String): String? =
    if (farmId.matches(id)) "/profile-avatars/$id.png" else null

internal const val SIGNED_FARM_AVATAR_PATH = "/api/v2/profile-avatars/"

/** Whether [url], server-relative or absolute, is a server's signed picture of preset [id]. */
fun isSignedFarmAvatar(id: String, url: String): Boolean =
    farmId.matches(id) && "$SIGNED_FARM_AVATAR_PATH$id." in url.substringBefore('?')

/** Keep server order. Grid keys must be unique and TV focus needs at least one cell. */
internal fun AvatarCatalog.pickerCategories(): List<AvatarCategory> {
    val seen = mutableSetOf<String>()
    return categories.mapNotNull { category ->
        if (category.id.isBlank() || category.label.isBlank()) return@mapNotNull null
        val presets = category.presets.filter {
            it.label.isNotBlank() && it.url == farmAvatarPath(it.id) && seen.add(it.id)
        }.map { preset ->
            // Only a path: the catalog cannot send the picker to another origin.
            preset.copy(imageUrl = preset.imageUrl?.takeIf { it.startsWith("$SIGNED_FARM_AVATAR_PATH${preset.id}.") })
        }
        if (presets.isEmpty()) null else category.copy(presets = presets)
    }
}
