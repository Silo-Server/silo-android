package org.siloserver.silo.model.section

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/** The kinds of row a page can hold (`GET /api/v2/sections/recipes`), by the server's own categories. */
@Serializable
data class RecipeCatalog(val categories: List<RecipeCategory>)

@Serializable
data class RecipeCategory(val recipes: List<RecipeDefinition> = emptyList())

/** One kind of row. [type] becomes the row's section type. */
@Serializable
data class RecipeDefinition(
    val type: String,
    val presets: List<RecipePreset> = emptyList(),
    @SerialName("admin_only") val adminOnly: Boolean = false,
)

/**
 * A ready-made variant of a recipe. The keys name catalog messages whose
 * English is the text beside them, as on [ResolvedSection.titleKey].
 */
@Serializable
data class RecipePreset(
    val key: String,
    @SerialName("display_name") val displayName: String,
    @SerialName("display_name_key") val displayNameKey: String? = null,
    @SerialName("description_short") val descriptionShort: String = "",
    @SerialName("description_short_key") val descriptionShortKey: String? = null,
    @SerialName("description_long") val descriptionLong: String = "",
    @SerialName("description_long_key") val descriptionLongKey: String? = null,
    @SerialName("default_params") val defaultParams: JsonObject = JsonObject(emptyMap()),
)
