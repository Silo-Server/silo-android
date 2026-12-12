package org.siloserver.silo.repository

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import org.siloserver.silo.model.section.ProfileSectionSetting
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.apiv2.ProfileSectionsV2Api

/**
 * Bumped after the acting profile's Home layout changed on the server, so
 * every Home on this device re-reads its rows in the new order.
 */
class HomeLayoutChanges {
    private val _revision = MutableStateFlow(0L)
    val revision: StateFlow<Long> = _revision.asStateFlow()

    fun changed() {
        _revision.update { it + 1 }
    }
}

/** The acting profile's Home rows as it sees them, pinned to the profile they were read for. */
data class ProfileHomeLayout(
    val owner: AuthScopeSnapshot,
    val rows: List<ProfileSectionSetting>,
    val scopedReplace: Boolean,
)

/**
 * Reads and writes the acting profile's Home row order and visibility on the
 * server. The server applies them to `/api/v2/home/sections` for that profile
 * on every device, and the admin sees and sets them in the profile's Home
 * sections card, so there is no device-local copy.
 */
class ProfileHomeLayoutRepository(
    private val api: ProfileSectionsV2Api,
    private val changes: HomeLayoutChanges,
    private val newId: () -> String = ::newOverrideId,
) {
    /**
     * Held by every editor's saves and reads. The repository outlives each
     * editor, so an editor reopened while an earlier one still saves reads
     * the layout after that save, not before it.
     */
    internal val editorLock = Mutex()

    suspend fun load(): ApiResult<ProfileHomeLayout> {
        val owner = api.capture() ?: return noProfile()
        // Probe once per editor load. A failed probe must not silently turn
        // a scoped save into a replacement of the entire page.
        val scoped = when (val flags = api.supportsScopedReplace(owner)) {
            is ApiResult.Success -> flags.data
            is ApiResult.Error -> return flags
            is ApiResult.NetworkError -> return flags
        }
        return when (val rows = api.homeSettings(owner)) {
            is ApiResult.Success -> ApiResult.Success(ProfileHomeLayout(owner, rows.data, scoped))
            is ApiResult.Error -> rows
            is ApiResult.NetworkError -> rows
        }
    }

    /**
     * Saves [rows] (the whole Home list in its new order, with each row's
     * visibility) as the profile's layout, keeping every other saved
     * customization. [baseline] is the list as the server last confirmed it;
     * see [buildHomeSectionOverrides].
     */
    suspend fun save(
        layout: ProfileHomeLayout,
        rows: List<ProfileSectionSetting>,
        baseline: List<ProfileSectionSetting>,
    ): ApiResult<Unit> {
        val owner = layout.owner
        val saved = when (val read = api.homeOverrides(owner)) {
            is ApiResult.Success -> read.data
            is ApiResult.Error -> return read
            is ApiResult.NetworkError -> return read
        }
        val overrides = buildHomeSectionOverrides(rows, saved, baseline, newId, layout.scopedReplace)
        val listedIds = if (layout.scopedReplace) rows.map { it.id } else null
        val result = api.replaceHome(owner, overrides, listedIds)
        if (result is ApiResult.Success) changes.changed()
        return result
    }

    /**
     * After a failed [save] for [owner]: the rows the server now has, or null
     * when they can't be read. A save whose reply was lost may still have
     * landed, or the layout changed elsewhere; when the rows differ from
     * [previous] (the rows last confirmed), Home re-reads as after a save.
     */
    suspend fun readBack(
        owner: AuthScopeSnapshot,
        previous: List<ProfileSectionSetting>,
    ): List<ProfileSectionSetting>? {
        val rows = (api.homeSettings(owner) as? ApiResult.Success)?.data ?: return null
        if (rows.map { it.id to it.hidden } != previous.map { it.id to it.hidden }) changes.changed()
        return rows
    }

    // No message, so the editor shows its own translated load error.
    private fun noProfile() = ApiResult.Error(0, "identity_changed", "")
}

@OptIn(kotlin.uuid.ExperimentalUuidApi::class)
private fun newOverrideId(): String = kotlin.uuid.Uuid.random().toString()

/**
 * The rows both lists have are in the same order and shown or hidden alike.
 * A row the admin added or removed in the meantime doesn't count against it.
 */
fun List<ProfileSectionSetting>.sameLayoutAs(other: List<ProfileSectionSetting>): Boolean {
    val shared = map { it.id }.toSet().intersect(other.map { it.id }.toSet())
    fun List<ProfileSectionSetting>.layout() = filter { it.id in shared }.map { it.id to it.hidden }
    return layout() == other.layout()
}
