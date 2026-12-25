package org.siloserver.silo.network.apiv2

import io.ktor.client.HttpClient
import io.ktor.client.request.*
import io.ktor.client.statement.HttpResponse
import io.ktor.http.content.TextContent
import io.ktor.http.*
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.*
import org.siloserver.silo.model.section.ProfileSectionSetting
import org.siloserver.silo.model.section.RecipeCatalog
import org.siloserver.silo.model.section.RecipeDefinition
import org.siloserver.silo.model.section.SectionOverride
import org.siloserver.silo.network.*

/**
 * The acting profile's Home or library Recommended layout. The scope and
 * profile stay the same for the settings read, override read and replacement.
 */
class ProfileSectionsV2Api(
    private val client: HttpClient,
    private val tokens: TokenManager,
    private val gate: ApiV2Gate,
    private val nonReplayingClient: HttpClient = client,
) {
    @Serializable
    private data class OverrideSet(
        val overrides: List<SectionOverride>,
        @SerialName("listed_ids") val listedIds: List<String>?,
    )

    @Serializable
    private data class Flags(@SerialName("scoped_override_replace") val scoped: Boolean = false)

    suspend fun supportsScopedReplace(owner: AuthScopeSnapshot): ApiResult<Boolean> =
        exchange<Flags, Boolean>(owner, HttpStatusCode.OK, {
            client.get("/api/v2/profile/sections/flags") {
                authScope(owner)
                requireSiloAuth()
            }
        }) { it.scoped }

    suspend fun capture(): AuthScopeSnapshot? = tokens.captureProfileScope()

    /** Rows in profile order, hidden rows included. A null library selects Home. */
    suspend fun settings(owner: AuthScopeSnapshot, libraryId: Int? = null): ApiResult<List<ProfileSectionSetting>> =
        exchange<JsonObject, List<ProfileSectionSetting>>(owner, HttpStatusCode.OK, {
            client.get("/api/v2/profile/sections/settings") { scoped(owner, libraryId) }
        }) { body ->
            // Both editors use the ID for lazy list keys, moves and visibility.
            val ids = mutableSetOf<String>()
            items(body, ProfileSectionSetting.serializer()).also { rows ->
                require(rows.all { it.id.isNotBlank() && ids.add(it.id) })
            }
        }

    suspend fun overrides(owner: AuthScopeSnapshot, libraryId: Int? = null): ApiResult<List<SectionOverride>> =
        exchange<JsonObject, List<SectionOverride>>(owner, HttpStatusCode.OK, {
            client.get("/api/v2/profile/sections") { scoped(owner, libraryId) }
        }) { body -> items(body, SectionOverride.serializer()) }

    /** Older servers require the whole page and reject listed_ids. */
    suspend fun replace(
        owner: AuthScopeSnapshot,
        overrides: List<SectionOverride>,
        listedIds: List<String>? = null,
        libraryId: Int? = null,
    ): ApiResult<Unit> =
        exchange<Unit, Unit>(owner, HttpStatusCode.NoContent, {
            nonReplayingClient.put("/api/v2/profile/sections") {
                scoped(owner, libraryId)
                singleAttempt()
                val body = OverrideSet(overrides, listedIds)
                setBody(TextContent(SiloJson.encodeToString(OverrideSet.serializer(), body), ContentType.Application.Json))
            }
        }) { }

    /** The recipes this viewer's pages can hold, and the presets of each. */
    suspend fun recipes(owner: AuthScopeSnapshot): ApiResult<List<RecipeDefinition>> =
        exchange<RecipeCatalog, List<RecipeDefinition>>(owner, HttpStatusCode.OK, {
            client.get("/api/v2/sections/recipes") {
                authScope(owner)
                requireSiloAuth()
            }
        }) { catalog -> catalog.categories.flatMap { it.recipes } }

    /** Deletes every override of the page, so it follows the server's layout again. */
    suspend fun reset(owner: AuthScopeSnapshot, libraryId: Int? = null): ApiResult<Unit> =
        exchange<Unit, Unit>(owner, HttpStatusCode.NoContent, {
            nonReplayingClient.delete("/api/v2/profile/sections") {
                scoped(owner, libraryId)
                singleAttempt()
            }
        }) { }

    private suspend inline fun <reified T, R> exchange(
        owner: AuthScopeSnapshot,
        status: HttpStatusCode,
        crossinline block: suspend () -> HttpResponse,
        crossinline project: (T) -> R,
    ): ApiResult<R> = ownedV2Call<T, R>(gate, tokens, owner, OwnerPolicy.PROFILE, status, { block() }, project)

    private fun HttpRequestBuilder.scoped(owner: AuthScopeSnapshot, libraryId: Int?) {
        authScope(owner)
        requireSiloAuth()
        parameter("scope", if (libraryId == null) "home" else "library")
        if (libraryId != null) parameter("library_id", libraryId)
    }

    private fun <T> items(body: JsonObject, serializer: kotlinx.serialization.KSerializer<T>): List<T> {
        val rows = requireNotNull(body["items"] as? JsonArray) { "Missing items." }
        return SiloJson.decodeFromJsonElement(ListSerializer(serializer), rows)
    }
}
