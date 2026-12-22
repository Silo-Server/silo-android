package org.siloserver.silo.model.request

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class RequestOptionValue(val value: String, val label: String)

@Serializable
data class RequestOption(
    val version: String = "",
    val key: String,
    val label: String,
    val destination: String = "",
    val default: String = "",
    val choices: List<RequestOptionValue>,
    @SerialName("single_profile") val singleProfile: Boolean = false,
)

@Serializable
data class RequestOffer(
    @SerialName("requested_version") val requestedVersion: String? = null,
    @SerialName("included_versions") val includedVersions: List<String> = emptyList(),
    val selections: List<RequestSelection> = emptyList(),
    val versions: List<RequestVersion> = emptyList(),
    val profiles: List<RequestProfile> = emptyList(),
    val offer: String,
    val options: List<RequestOption>,
    @SerialName("automatic_unavailable") val automaticUnavailable: Boolean = false,
    val upgrade: Boolean = false,
) {
    val explicitOnly get() = upgrade || automaticUnavailable
}

@Serializable
data class RequestProfile(val version: String, val editable: Boolean, val label: String = "")

@Serializable
data class RequestVersion(
    val version: String,
    val offer: String,
    val options: List<RequestOption>,
    val profiles: List<RequestProfile> = emptyList(),
    val includes: List<String> = emptyList(),
    @SerialName("requires_approval") val requiresApproval: Boolean = false,
    @SerialName("available_seasons") val availableSeasons: List<Int> = emptyList(),
)

@Serializable
data class RequestIntent(val selection: String, val offer: String, val version: Int = 1)

@Serializable
data class RequestSeason(
    @SerialName("season_number") val number: Int,
    val requested: Boolean = false,
    val availability: String = RequestAvailability.Missing,
    @SerialName("air_date") val airDate: String = "",
    @SerialName("episode_count") val episodeCount: Int? = null,
)

/**
 * The seasons a request that names none stands for, as the server resolves it:
 * every regular season that has started airing and isn't complete in the
 * library. None for a movie; null when the title's season list doesn't say.
 * [today] is the UTC date, `YYYY-MM-DD`.
 */
fun RequestMediaDetail.unnamedSeasons(today: String): Set<Int>? {
    if (mediaType != RequestMediaType.Series) return emptySet()
    if (seasons.isEmpty() || seasons.any { it.episodeCount == null }) return null
    return seasons.filter {
        it.number > 0 && it.episodeCount != 0 && it.airDate.isNotEmpty() && it.airDate <= today &&
            it.availability != RequestAvailability.Available
    }.map { it.number }.toSet()
}

/** Only the list of eligible seasons survives a scope change. Even an identical
 * field key in the new offer can refer to a different destination. */
data class RequestDraft(
    val editingId: String? = null,
    val titleOffer: RequestOffer,
    val offer: RequestOffer? = titleOffer,
    val version: String? = null,
    val seasonChoices: List<Int> = emptyList(),
    val seasons: List<Int> = emptyList(),
    val picks: Map<String, String> = emptyMap(),
    val stale: Boolean = false,
    /** The chosen version offers none of the picked seasons. Naming none would ask for every missing one, so the viewer chooses again. */
    val seasonsNeeded: Boolean = false,
) {
    val versions get() = titleOffer.versions.filter { it.version in setOf("standard", "uhd", "both") }
    val selected get() = offer?.versions?.find { it.version == version }
    val automatic get() = version == null && !titleOffer.explicitOnly && offer?.explicitOnly == false
    val fields get() = if (automatic) offer?.options.orEmpty() else selected?.options.orEmpty()
    val profiles get() = if (automatic) offer?.profiles.orEmpty() else selected?.profiles.orEmpty()
    val availableSeasons: List<Int>
        get() {
            val offered = versions.find { it.version == version }?.availableSeasons.orEmpty()
            return if (titleOffer.upgrade || offered.isNotEmpty()) offered else seasonChoices
        }

    /** Something was chosen since the offer loaded. */
    val isTouched get() = version != null || seasons.isNotEmpty() || seasonsNeeded || picks.isNotEmpty()

    fun value(field: RequestOption): String = picks[field.key] ?: field.default

    /** The chosen settings as a saved request lists them. */
    val chosen: List<SavedRequestOption>
        get() = fields.mapNotNull { field ->
            val choice = field.choices.find { it.value == value(field) } ?: return@mapNotNull null
            SavedRequestOption(field.label, choice.label, field.version, field.destination)
        }

    fun applyTo(request: CreateMediaRequest): CreateMediaRequest? {
        if (seasonsNeeded) return null
        val current = offer ?: return null
        if (editingId != null && fields.isEmpty()) return null
        if (!automatic && selected == null) return null
        if (request.mediaType == RequestMediaType.Series && titleOffer.upgrade && seasons.isEmpty()) return null
        val token = (selected?.offer ?: current.offer).takeIf { it.isNotBlank() }
        if (token == null && (!automatic || fields.isNotEmpty())) return null
        val values = fields.associate { field ->
            val choice = value(field)
            if (choice.isBlank() || field.choices.none { it.value == choice }) return null
            field.key to choice
        }
        return request.copy(
            seasons = seasons.takeIf { it.isNotEmpty() },
            intent = selected?.let { RequestIntent(it.version, it.offer) },
            optionsOffer = token,
            options = values.takeIf { token != null },
        )
    }
}

@Serializable
data class RequestSelection(
    val id: String,
    val version: String,
    /** Names of the provider result and its companions; the version of such a selection is only `automatic`. */
    @SerialName("result_labels") val resultLabels: List<String> = emptyList(),
    val status: String,
    val seasons: List<Int> = emptyList(),
    @SerialName("requested_by_viewer") val requestedByViewer: Boolean = false,
    val following: Boolean = false,
    @SerialName("can_cancel") val canCancel: Boolean = false,
)

@Serializable
data class PendingRequestSettings(
    @SerialName("options_offer") val offer: String,
    val options: Map<String, String>,
)

@Serializable
data class SavedRequestOption(
    val label: String,
    @SerialName("value_label") val valueLabel: String,
    val version: String = "",
    val destination: String = "",
)
