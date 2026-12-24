package org.siloserver.silo.network.apiv2

import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.request.*
import io.ktor.client.request.forms.*
import io.ktor.http.*
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import org.siloserver.silo.model.metadata.MetadataTranslationJob
import org.siloserver.silo.network.*
import org.siloserver.silo.network.api.ProfileApi

@Serializable
data class CurationCapabilities(
    @SerialName("item_metadata_reset") val reset: Boolean = false,
    @SerialName("image_slot_locks") val slotLocks: Boolean = false,
    @SerialName("episode_stills") val stills: Boolean = false,
    @SerialName("lock_changes") val lockChanges: Boolean = false,
)

@Serializable
data class MatchHints(val title: String, val year: Int, @SerialName("provider_ids") val ids: Map<String, String>)

@Serializable
data class MatchCandidate(
    val title: String,
    val year: Int,
    @SerialName("provider_ids") val ids: Map<String, String>,
    @SerialName("original_title") val original: String? = null,
    @SerialName("matched_title") val matched: String? = null,
    @SerialName("title_is_fallback") val fallback: Boolean = false,
    @SerialName("image_url") val image: String? = null,
    @SerialName("match_score") val score: Double? = null,
    @SerialName("match_reasons") val reasons: List<String>? = null,
    val sources: List<String> = emptyList(),
    val overview: String? = null,
) {
    val displayTitle get() = matched?.takeIf { fallback && it.isNotBlank() } ?: title
}

@Serializable
data class MatchResults(val candidates: List<MatchCandidate>, val truncated: Boolean)

@Serializable
data class CurationFile(
    @SerialName("library_id") val library: String,
    @SerialName("file_path") val path: String,
    @SerialName("observed_root_path") val root: String = "",
)

@Serializable
data class CurationImage(
    val type: String,
    val url: String,
    @SerialName("original_url") val original: String,
    @SerialName("provider_id") val provider: String,
    val language: String,
    val width: Int,
    val height: Int,
) {
    val textless get() = language.isBlank() || language.equals("xx", true)
    fun isCurrent(current: Map<String, String>) = original.startsWith("upload://") ||
        (original.isNotBlank() && original == current["${type}_url"])
}

@Serializable
data class CurationImages(
    val items: List<CurationImage>,
    val current: Map<String, String>,
    val page: PageInfo,
    @SerialName("provider_errors") val errors: Map<String, String> = emptyMap(),
)

@Serializable
data class RefreshJob(
    val id: String,
    val state: String,
    val terminal: Boolean,
    @SerialName("item_result") val result: Result? = null,
) {
    @Serializable
    data class Result(
        @SerialName("detail_content_id") val detail: String? = null,
        @SerialName("refresh_content_id") val refreshed: String? = null,
    )
    @kotlinx.serialization.Transient
    var retryAfterMillis = 5_000L
    val success get() = state == "completed" || state == "succeeded"
    val finished get() = terminal || success || state in setOf("failed", "cancelled", "canceled", "interrupted")
}

@Serializable private data class FilePage(val items: List<CurationFile>, val page: PageInfo)
@Serializable private data class TranslationJobs(val jobs: List<MetadataTranslationJob>)
@Serializable private data class Changed(@SerialName("content_id") val id: String)
@Serializable private data class AppliedMatch(@SerialName("content_id") val id: String, val updated: Boolean)

class CurationException(val failure: ApiResult<*>) : Exception()

private fun <T> ApiResult<T>.value(): T = when (this) {
    is ApiResult.Success -> data
    else -> throw CurationException(this)
}

/** A session never recaptures credentials from a later login or profile. */
class MetadataCurationApi(
    private val client: HttpClient,
    private val tokens: TokenManager,
    private val gate: ApiV2Gate,
    private val profiles: ProfileApi,
) {
    suspend fun connect(owner: AuthScopeSnapshot): Session? {
        val profileId = owner.profileId?.takeIf { it.isNotBlank() } ?: return null
        var backoff = 1_000L
        while (owner.stillOwns(tokens) && !tokens.hasTemporaryScope()) {
            try {
                return discover(owner, profileId)
            } catch (e: CurationException) {
                val retry = when (val failure = e.failure) {
                    is ApiResult.NetworkError -> true
                    is ApiResult.Error -> failure.code in 500..599 || failure.code == 408 || failure.code == 429
                    is ApiResult.Success -> false
                }
                if (!retry) return null
                delay(backoff)
                backoff = (backoff * 2).coerceAtMost(60_000L)
            }
        }
        return null
    }

    private suspend fun discover(owner: AuthScopeSnapshot, profileId: String): Session? = coroutineScope {
        // Both reads use the captured login. Handle account denial first, even
        // when the profile request fails transiently or is still in flight.
        val profileList = async { profiles.listProfiles(owner) }
        val account = ownedV2Call<Account, Account>(gate, tokens, owner, block = {
            client.get("/api/v2/account/me") { authScope(owner); requireSiloAuth() }
        }) { it }.value()
        val delegated = account.permissions.orEmpty().contains("metadata_curation")
        if (!delegated && account.role.wire != "admin") {
            profileList.cancel()
            return@coroutineScope null
        }
        val profile = profileList.await().value().profiles.singleOrNull { it.id == profileId }
            ?: return@coroutineScope null
        val admin = account.role.wire == "admin" && profile.isPrimary
        if (!admin && !delegated) return@coroutineScope null
        Session(owner, admin).takeIf { it.current() }
    }

    inner class Session internal constructor(
        val owner: AuthScopeSnapshot,
        val admin: Boolean,
    ) {
        suspend fun current() = owner.stillOwns(tokens) && !tokens.hasTemporaryScope()

        suspend fun capabilities(): CurationCapabilities? {
            if (!admin || !current()) return null
            return ownedV2Call<CurationCapabilities, CurationCapabilities>(gate, tokens, owner, block = {
                client.get("/api/v2/admin/catalog/capabilities") { authScope(owner); requireSiloAuth() }
            }) { it }.getOrNull()
        }

        private suspend inline fun <reified T> call(
            path: String,
            method: HttpMethod = HttpMethod.Get,
            body: JsonObject? = null,
            crossinline configure: HttpRequestBuilder.() -> Unit = {},
        ): T {
            var retry: Long? = null
            return ownedV2Call<T, T>(gate, tokens, owner, block = {
                client.request("/api/v2/$path") {
                    authScope(owner)
                    requireSiloAuth()
                    this.method = method
                    timeout { requestTimeoutMillis = 90_000 }
                    if (method != HttpMethod.Get) {
                        freshSiloAuth()
                        singleAttempt()
                    }
                    if (body != null) {
                        contentType(ContentType.Application.Json)
                        setBody(body)
                    }
                    configure()
                }.also { retry = it.headers[HttpHeaders.RetryAfter]?.toLongOrNull() }
            }) { result ->
                if (result is RefreshJob) {
                    require(result.id.isNotBlank())
                    result.retryAfterMillis = (retry ?: 5).coerceIn(1, 60) * 1000
                }
                result
            }.value()
        }

        private fun item(id: String) = "admin/items/${id.encodeURLPathPart()}"

        // Preserve absent, explicit null and empty values in the PATCH editor.
        suspend fun detail(id: String, library: String?) =
            call<JsonObject>("catalog/items/${id.encodeURLPathPart()}") { library?.let { parameter("library_id", it) } }
                .also { require(it["content_id"]?.jsonPrimitive?.content == id) }

        suspend fun patch(id: String, body: JsonObject) =
            call<Changed>("${item(id)}/metadata", HttpMethod.Patch, body).id

        suspend fun hints(id: String, library: String?) =
            call<MatchHints>("${item(id)}/match/hints") { library?.let { parameter("library_id", it) } }

        suspend fun search(id: String, body: JsonObject) =
            call<MatchResults>("${item(id)}/match/search", HttpMethod.Post, body)

        suspend fun apply(id: String, library: String?, candidate: MatchCandidate) =
            call<AppliedMatch>("${item(id)}/match/apply", HttpMethod.Post, buildJsonObject {
                put("provider_ids", JsonObject(candidate.ids.mapValues { JsonPrimitive(it.value) }))
                library?.let { put("library_id", it) }
            }).also { require(it.updated && it.id.isNotBlank()) }.id

        private suspend fun pages(fetch: suspend (String?) -> PageInfo) {
            val seen = mutableSetOf<String>()
            var cursor: String? = null
            while (true) {
                val page = fetch(cursor)
                if (!page.hasMore) return
                cursor = requireNotNull(page.nextCursor)
                require(cursor.isNotBlank() && seen.add(cursor))
            }
        }

        suspend fun libraries() = call<UserLibrariesV2>("user/libraries").project()

        suspend fun files(id: String): List<CurationFile> {
            check(admin)
            val files = mutableListOf<CurationFile>()
            pages { cursor ->
                val page = call<FilePage>("${item(id)}/files") {
                    parameter("limit", 200)
                    cursor?.let { parameter("cursor", it) }
                }
                files += page.items
                page.page
            }
            return files
        }

        suspend fun images(id: String): CurationImages {
            check(admin)
            val images = mutableListOf<CurationImage>()
            val errors = mutableMapOf<String, String>()
            lateinit var last: CurationImages
            pages { cursor ->
                last = call("${item(id)}/images") {
                    parameter("limit", 200)
                    cursor?.let { parameter("cursor", it) }
                }
                images += last.items
                errors += last.errors
                last.page
            }
            return last.copy(items = images.distinctBy { it.type to it.original }, errors = errors)
        }

        suspend fun select(id: String, image: CurationImage) {
            check(admin)
            call<Changed>("${item(id)}/images/apply", HttpMethod.Post, buildJsonObject {
                put("type", image.type)
                put("original_url", image.original)
                put("provider_id", image.provider)
            })
        }

        suspend fun upload(id: String, slot: String, bytes: ByteArray, mime: String) {
            check(admin)
            require(bytes.size in 1..10 * 1024 * 1024 && mime in setOf("image/jpeg", "image/png", "image/webp"))
            call<Changed>("${item(id)}/images/upload", HttpMethod.Post) {
                setBody(MultiPartFormDataContent(formData {
                    append("type", slot)
                    append("image", bytes, Headers.build {
                        append(HttpHeaders.ContentType, mime)
                        append(HttpHeaders.ContentDisposition, "filename=artwork.${mime.substringAfter('/')}")
                    })
                }))
            }
        }

        suspend fun refresh(id: String, library: String?, mode: String) =
            call<RefreshJob>("${item(id)}/refresh-metadata", HttpMethod.Post, buildJsonObject {
                put("mode", mode)
                library?.let { put("library_id", it) }
            })

        suspend fun job(id: String) = call<RefreshJob>("admin/jobs/${id.encodeURLPathPart()}").also { require(it.id == id) }

        suspend fun translate(id: String, language: String, children: Boolean, force: Boolean) =
            call<MetadataTranslationJob>("${item(id)}/metadata-translation", HttpMethod.Post, buildJsonObject {
                put("target_language", language)
                put("include_children", children)
                put("force", force)
            }).also { require(it.contentId == id && it.id.isNotBlank()) }

        suspend fun translation(job: MetadataTranslationJob) =
            call<TranslationJobs>("${item(job.contentId)}/metadata-translation/jobs").jobs
                .singleOrNull { it.id == job.id && it.contentId == job.contentId }
    }
}
